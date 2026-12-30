package com.agent.platform.service;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.entity.AiChunk;
import com.agent.platform.entity.AiDocument;
import com.agent.platform.entity.AiKnowledgeBase;
import com.agent.platform.mapper.ChunkMapper;
import com.agent.platform.mapper.DocumentMapper;
import com.agent.platform.mapper.KnowledgeBaseMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * Production-grade RAG Knowledge Base Service:
 *   - Multi-KB grouping with user isolation
 *   - Async document ingestion pipeline (PENDING -> PROCESSING -> COMPLETED/FAILED)
 *   - Multi-format parsing (TXT / MD / PDF / DOCX)
 *   - Qwen text-embedding-v4 (1024d) + Qdrant HNSW + MySQL Lexical RRF + gte-rerank-v2 Two-Stage RAG
 *   - Clean cascading deletion (Qdrant vectors + MySQL chunks/doc + disk file)
 *
 * Concurrency guards:
 *   - Per-document generation token invalidates superseded in-flight ingestion tasks
 *   - CAS state claim prevents concurrent duplicate ingestion / retry
 *   - Qdrant write compensation when MySQL chunk insert fails
 */
@Slf4j
@Service
public class KnowledgeBaseService {

    public static final String ST_PENDING = "PENDING";
    public static final String ST_PROCESSING = "PROCESSING";
    public static final String ST_COMPLETED = "COMPLETED";
    public static final String ST_FAILED = "FAILED";

    private static final int MAX_TOP_K = 15;
    private static final long VECTOR_TIMEOUT_MS = 8_000L;
    private static final long LEXICAL_TIMEOUT_MS = 5_000L;
    private static final long MAX_UPLOAD_BYTES = 50L * 1024 * 1024;

    private final KnowledgeBaseMapper kbMapper;
    private final DocumentMapper documentMapper;
    private final ChunkMapper chunkMapper;
    private final DocumentParserService parserService;
    private final TextChunker textChunker;
    private final QwenEmbeddingService embeddingService;
    private final QwenRerankService rerankService;
    private final QdrantClientService qdrantClient;
    private final HybridSearchFusion hybridFusion;
    private final io.micrometer.core.instrument.MeterRegistry meterRegistry;
    private final Executor ragRetrievalExecutor;
    private final KnowledgeBaseService self;
    private final SemanticSearchCache semanticSearchCache;

    /** Per-document ingestion generation: incremented on retry/delete to supersede old in-flight tasks. */
    private final ConcurrentHashMap<Long, Long> ingestionGeneration = new ConcurrentHashMap<>();

    @Value("${app.kb.upload-dir:./data/kb/uploads}")
    private String uploadDir;

    @Value("${app.kb.default-chunk-size:450}")
    private int defaultChunkSize;

    @Value("${app.kb.default-chunk-overlap:80}")
    private int defaultChunkOverlap;

    @Value("${app.kb.stuck-timeout-minutes:10}")
    private long stuckTimeoutMinutes = 10;

    /**
     * Backward-compatible constructor for unit tests / manual wiring without semantic cache.
     * Spring uses the 13-arg {@link Autowired} constructor below so the cache is wired in production.
     */
    public KnowledgeBaseService(KnowledgeBaseMapper kbMapper,
                                DocumentMapper documentMapper,
                                ChunkMapper chunkMapper,
                                DocumentParserService parserService,
                                TextChunker textChunker,
                                QwenEmbeddingService embeddingService,
                                QwenRerankService rerankService,
                                QdrantClientService qdrantClient,
                                HybridSearchFusion hybridFusion,
                                io.micrometer.core.instrument.MeterRegistry meterRegistry,
                                Executor ragRetrievalExecutor,
                                KnowledgeBaseService self) {
        this(kbMapper, documentMapper, chunkMapper, parserService, textChunker, embeddingService,
                rerankService, qdrantClient, hybridFusion, meterRegistry, ragRetrievalExecutor, self, null);
    }

    @Autowired
    public KnowledgeBaseService(KnowledgeBaseMapper kbMapper,
                                DocumentMapper documentMapper,
                                ChunkMapper chunkMapper,
                                DocumentParserService parserService,
                                TextChunker textChunker,
                                QwenEmbeddingService embeddingService,
                                QwenRerankService rerankService,
                                QdrantClientService qdrantClient,
                                HybridSearchFusion hybridFusion,
                                io.micrometer.core.instrument.MeterRegistry meterRegistry,
                                @Qualifier("ragRetrievalExecutor") Executor ragRetrievalExecutor,
                                @Lazy KnowledgeBaseService self,
                                SemanticSearchCache semanticSearchCache) {
        this.kbMapper = kbMapper;
        this.documentMapper = documentMapper;
        this.chunkMapper = chunkMapper;
        this.parserService = parserService;
        this.textChunker = textChunker;
        this.embeddingService = embeddingService;
        this.rerankService = rerankService;
        this.qdrantClient = qdrantClient;
        this.hybridFusion = hybridFusion;
        this.meterRegistry = meterRegistry;
        this.ragRetrievalExecutor = ragRetrievalExecutor;
        this.self = self;
        this.semanticSearchCache = semanticSearchCache;
    }

    // ==================== Knowledge Base CRUD ====================

    public List<AiKnowledgeBase> listKbs(Long userId) {
        return kbMapper.selectList(
                Wrappers.<AiKnowledgeBase>lambdaQuery()
                        .eq(AiKnowledgeBase::getUserId, userId)
                        .orderByDesc(AiKnowledgeBase::getId));
    }

    public List<Long> filterOwnedKbIds(Long userId, List<Long> kbIds) {
        if (kbIds == null || kbIds.isEmpty()) return List.of();
        return kbMapper.selectList(
                Wrappers.<AiKnowledgeBase>lambdaQuery()
                        .eq(AiKnowledgeBase::getUserId, userId)
                        .in(AiKnowledgeBase::getId, kbIds))
                .stream().map(AiKnowledgeBase::getId).toList();
    }

    public AiKnowledgeBase createKb(Long userId, SaveKbReq req) {
        AiKnowledgeBase kb = new AiKnowledgeBase();
        kb.setUserId(userId);
        kb.setName(req.getName().trim());
        kb.setDescription(req.getDescription() == null ? "" : req.getDescription().trim());
        kb.setChunkSize(req.getChunkSize() == null ? defaultChunkSize : Math.max(150, Math.min(2000, req.getChunkSize())));
        kb.setChunkOverlap(req.getChunkOverlap() == null ? defaultChunkOverlap : Math.max(0, Math.min(400, req.getChunkOverlap())));
        kb.setDocCount(0);
        kbMapper.insert(kb);
        return kb;
    }

    @Transactional(rollbackFor = Exception.class)
    public void deleteKb(Long userId, Long kbId) {
        AiKnowledgeBase kb = requireOwnedKb(userId, kbId);
        List<AiDocument> docs = documentMapper.selectList(
                Wrappers.<AiDocument>lambdaQuery().eq(AiDocument::getKbId, kb.getId()));
        // Invalidate in-flight ingestion tasks for every document under this KB
        for (AiDocument d : docs) {
            ingestionGeneration.merge(d.getId(), 1L, Long::sum);
        }
        // 1. Delete vectors in Qdrant (failure propagates so caller can retry; no silent orphan vectors)
        qdrantDeleteByKb(userId, kb.getId());
        // 2. Delete chunks & documents in MySQL
        chunkMapper.delete(Wrappers.<AiChunk>lambdaQuery().eq(AiChunk::getKbId, kb.getId()));
        documentMapper.delete(Wrappers.<AiDocument>lambdaQuery().eq(AiDocument::getKbId, kb.getId()));
        kbMapper.deleteById(kb.getId());
        // 3. Delete uploaded files on disk
        for (AiDocument d : docs) {
            deleteFileQuietly(d.getStoragePath());
        }
        invalidateSearchCache(userId, kb.getId());
    }

    // ==================== Document Upload & Async Ingestion ====================

    public AiDocument uploadDocument(Long userId, Long kbId, MultipartFile file) throws IOException {
        AiKnowledgeBase kb = requireOwnedKb(userId, kbId);
        if (file == null || file.isEmpty()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "上传文件为空");
        }
        if (file.getSize() > MAX_UPLOAD_BYTES) {
            throw new BusinessException(ErrorCode.BAD_REQUEST,
                    "文件大小超出上限（" + file.getSize() + " 字节 > " + MAX_UPLOAD_BYTES + " 字节），请拆分后上传");
        }
        String filename = parserService.sanitizeFilename(file.getOriginalFilename());
        String ext = parserService.extractExtension(filename);

        Path dir = Path.of(uploadDir, "u" + userId, "kb" + kbId).toAbsolutePath().normalize();
        Files.createDirectories(dir);
        String savedName = UUID.randomUUID().toString().replace("-", "").substring(0, 12) + "_" + filename;
        Path savedPath = dir.resolve(savedName).normalize();
        if (!savedPath.startsWith(dir)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "非法存储路径");
        }
        file.transferTo(savedPath);

        AiDocument doc = new AiDocument();
        doc.setKbId(kb.getId());
        doc.setUserId(userId);
        doc.setFilename(filename);
        doc.setStoragePath(savedPath.toString());
        doc.setFileType(ext);
        doc.setFileSize(file.getSize());
        doc.setChunkCount(0);
        doc.setStatus(ST_PENDING);
        documentMapper.insert(doc);

        long gen = ingestionGeneration.merge(doc.getId(), 1L, Long::sum);
        refreshKbDocCount(kb.getId());
        invalidateSearchCache(userId, kb.getId());
        // Dispatch async ingestion via Spring proxy
        self.processDocumentAsync(doc.getId(), kb.getChunkSize(), kb.getChunkOverlap(), gen);
        return doc;
    }

    @Async("ragIngestionExecutor")
    public void processDocumentAsync(Long docId, int chunkSize, int chunkOverlap, long expectedGen) {
        AiDocument doc = documentMapper.selectById(docId);
        if (doc == null) {
            return;
        }
        try {
            Long currentGen = ingestionGeneration.get(docId);
            if (currentGen != null && currentGen != expectedGen) {
                log.info("Ingestion superseded before start: docId={}, expectedGen={}, currentGen={}", docId, expectedGen, currentGen);
                return;
            }

            // CAS claim: only PENDING/FAILED may transition to PROCESSING; blocks concurrent duplicate ingestion
            AiDocument claim = new AiDocument();
            claim.setStatus(ST_PROCESSING);
            claim.setErrorMessage(null);
            int claimed = documentMapper.update(claim,
                    Wrappers.<AiDocument>lambdaQuery()
                            .eq(AiDocument::getId, docId)
                            .eq(AiDocument::getUserId, doc.getUserId())
                            .in(AiDocument::getStatus, ST_PENDING, ST_FAILED));
            if (claimed == 0) {
                log.info("Document {} already claimed by another ingestion task, skip.", docId);
                return;
            }

            List<AiChunk> chunkRows = new ArrayList<>();
            String rawText = parserService.parseText(Path.of(doc.getStoragePath()), doc.getFileType());
            List<String> pieces = textChunker.chunk(rawText, chunkSize, chunkOverlap);
            if (pieces.isEmpty()) {
                throw new BusinessException(ErrorCode.RAG_ERROR, "文档内容为空，无法切分");
            }

            List<List<Double>> vectors = embeddingService.embedBatch(pieces);

            List<QdrantClientService.QdrantPoint> qdrantPoints = new ArrayList<>(pieces.size());
            for (int i = 0; i < pieces.size(); i++) {
                // Deterministic point id per (KB, doc, chunk) so re-ingestion / retry overwrites the same
                // points idempotently instead of duplicating vectors left by an earlier attempt.
                String pointId = UUID.nameUUIDFromBytes(
                        ("kb:" + doc.getKbId() + ":doc:" + doc.getId() + ":chunk:" + i)
                                .getBytes(StandardCharsets.UTF_8)).toString();
                String text = pieces.get(i);

                AiChunk row = new AiChunk();
                row.setDocId(doc.getId());
                row.setKbId(doc.getKbId());
                row.setUserId(doc.getUserId());
                row.setChunkIndex(i);
                row.setPointId(pointId);
                row.setContent(text);
                row.setCharCount(text.length());
                chunkRows.add(row);

                Map<String, Object> payload = Map.of(
                        "user_id", doc.getUserId(),
                        "kb_id", doc.getKbId(),
                        "doc_id", doc.getId(),
                        "filename", doc.getFilename(),
                        "chunk_index", i,
                        "content", text
                );
                qdrantPoints.add(new QdrantClientService.QdrantPoint(pointId, vectors.get(i), payload));
            }

            // Abort if superseded (retry/delete) before any write
            if (!generationCurrent(docId, expectedGen)) {
                log.info("Ingestion superseded before write: docId={}", docId);
                return;
            }

            qdrantClient.upsertPoints(qdrantPoints);
            try {
                chunkMapper.insert(chunkRows);
            } catch (Exception dbEx) {
                // Compensate: remove the Qdrant points just written so no orphan vector remains retrievable
                log.error("MySQL chunk insert failed for docId={}, compensating Qdrant vectors: {}", docId, dbEx.getMessage());
                try {
                    qdrantDeleteByDoc(doc.getUserId(), docId);
                } catch (Exception cleanupEx) {
                    log.error("Qdrant compensation delete failed for docId={}: {}", docId, cleanupEx.getMessage());
                }
                throw dbEx;
            }

            // Abort + clean our own partial writes if superseded after writes
            if (!generationCurrent(docId, expectedGen)) {
                log.info("Ingestion superseded after write: docId={}, cleaning partial data", docId);
                qdrantDeleteByDoc(doc.getUserId(), docId);
                chunkMapper.delete(Wrappers.<AiChunk>lambdaQuery().eq(AiChunk::getDocId, docId));
                // Converge the still-PROCESSING row to FAILED; do not clobber a replacement task's row.
                convergeToFailedIfProcessing(docId, "入库任务已被新任务取代，部分数据已清理");
                return;
            }

            doc.setChunkCount(pieces.size());
            doc.setStatus(ST_COMPLETED);
            documentMapper.updateById(doc);
            log.info("Async RAG ingestion completed: docId={}, filename={}, chunks={}",
                    doc.getId(), doc.getFilename(), pieces.size());
        } catch (Throwable t) {
            // Catch Throwable so OOM/LinkageError etc. still leave a recoverable FAILED state instead of hanging in PROCESSING
            log.error("Async RAG ingestion failed for docId={}: {}", docId, t.getMessage(), t);
            markFailed(docId, t);
        } finally {
            invalidateSearchCache(doc.getUserId(), doc.getKbId());
        }
    }

    private boolean generationCurrent(Long docId, long expectedGen) {
        Long gen = ingestionGeneration.get(docId);
        return gen == null || gen == expectedGen;
    }

    private void markFailed(Long docId, Throwable t) {
        try {
            AiDocument patch = new AiDocument();
            patch.setId(docId);
            patch.setStatus(ST_FAILED);
            String msg = t.getMessage() == null ? "入库异常" : t.getMessage();
            patch.setErrorMessage(msg.length() > 480 ? msg.substring(0, 480) : msg);
            documentMapper.updateById(patch);
        } catch (Exception ignore) {
            log.error("Failed to persist FAILED state for docId={}: {}", docId, ignore.getMessage());
        }
    }

    /**
     * Converge a still-PROCESSING row to FAILED after the in-flight task was superseded. CAS-guarded on the
     * PROCESSING status so a replacement task's PENDING/COMPLETED row is never clobbered.
     */
    private void convergeToFailedIfProcessing(Long docId, String message) {
        try {
            AiDocument patch = new AiDocument();
            patch.setId(docId);
            patch.setStatus(ST_FAILED);
            patch.setErrorMessage(message);
            documentMapper.update(patch, Wrappers.<AiDocument>lambdaQuery()
                    .eq(AiDocument::getId, docId)
                    .eq(AiDocument::getStatus, ST_PROCESSING));
        } catch (Exception e) {
            log.error("Failed to converge superseded doc {} to FAILED: {}", docId, e.getMessage());
        }
    }

    private void qdrantDeleteByDoc(Long userId, Long docId) {
        if (qdrantClient != null) {
            qdrantClient.deleteByDocId(userId, docId);
        }
    }

    private void qdrantDeleteByKb(Long userId, Long kbId) {
        if (qdrantClient != null) {
            qdrantClient.deleteByKbId(userId, kbId);
        }
    }

    /**
     * Startup / manual recovery: mark PENDING/PROCESSING documents stuck beyond the timeout as FAILED.
     * Limited batch to avoid a full-table scan.
     */
    public int recoverStuckDocuments() {
        LocalDateTime cutoff = LocalDateTime.now().minusMinutes(stuckTimeoutMinutes);
        List<AiDocument> stuck = documentMapper.selectList(
                Wrappers.<AiDocument>lambdaQuery()
                        .in(AiDocument::getStatus, ST_PENDING, ST_PROCESSING)
                        .lt(AiDocument::getUpdatedTime, cutoff)
                        .last("LIMIT 100"));
        for (AiDocument d : stuck) {
            ingestionGeneration.merge(d.getId(), 1L, Long::sum);
            AiDocument patch = new AiDocument();
            patch.setId(d.getId());
            patch.setStatus(ST_FAILED);
            patch.setErrorMessage("入库超时中断，可点击重试");
            documentMapper.updateById(patch);
            invalidateSearchCache(d.getUserId(), d.getKbId());
            log.warn("Recovered stuck document docId={} (status={}) -> FAILED", d.getId(), d.getStatus());
        }
        return stuck.size();
    }

    public List<AiDocument> listDocuments(Long userId, Long kbId) {
        if (kbId != null) {
            requireOwnedKb(userId, kbId);
        }
        var q = Wrappers.<AiDocument>lambdaQuery().eq(AiDocument::getUserId, userId);
        if (kbId != null) {
            q.eq(AiDocument::getKbId, kbId);
        }
        return documentMapper.selectList(q.orderByDesc(AiDocument::getId));
    }

    public List<AiChunk> listChunks(Long userId, Long docId) {
        AiDocument doc = requireOwnedDoc(userId, docId);
        return chunkMapper.selectList(
                Wrappers.<AiChunk>lambdaQuery()
                        .eq(AiChunk::getDocId, doc.getId())
                        .orderByAsc(AiChunk::getChunkIndex));
    }

    public AiDocument retryDocument(Long userId, Long docId) {
        AiDocument doc = requireOwnedDoc(userId, docId);
        AiKnowledgeBase kb = requireOwnedKb(userId, doc.getKbId());
        if (doc.getStoragePath() == null || !Files.exists(Path.of(doc.getStoragePath()))) {
            throw new BusinessException(ErrorCode.RAG_ERROR, "原始上传文件已不存在，请重新上传文档");
        }
        if (ST_PROCESSING.equals(doc.getStatus())) {
            throw new BusinessException(ErrorCode.CONFLICT, "文档正在入库中，请勿重复重试");
        }

        // Invalidate any in-flight old task before claiming the retry
        long gen = ingestionGeneration.merge(docId, 1L, Long::sum);
        // Idempotent cleanup of previous vectors / chunks
        qdrantDeleteByDoc(userId, docId);
        chunkMapper.delete(Wrappers.<AiChunk>lambdaQuery().eq(AiChunk::getDocId, docId));

        AiDocument claim = new AiDocument();
        claim.setStatus(ST_PENDING);
        claim.setChunkCount(0);
        claim.setErrorMessage(null);
        int claimed = documentMapper.update(claim,
                Wrappers.<AiDocument>lambdaQuery()
                        .eq(AiDocument::getId, docId)
                        .eq(AiDocument::getUserId, userId)
                        .ne(AiDocument::getStatus, ST_PROCESSING));
        if (claimed == 0) {
            throw new BusinessException(ErrorCode.CONFLICT, "文档正在入库中，请勿重复重试");
        }
        invalidateSearchCache(userId, doc.getKbId());
        self.processDocumentAsync(docId, kb.getChunkSize(), kb.getChunkOverlap(), gen);
        return documentMapper.selectById(docId);
    }

    @Transactional(rollbackFor = Exception.class)
    public void deleteDocument(Long userId, Long docId) {
        AiDocument doc = requireOwnedDoc(userId, docId);
        // Supersede any in-flight ingestion for this document
        ingestionGeneration.merge(docId, 1L, Long::sum);
        // 1. Delete vectors from Qdrant (failure propagates; caller may retry)
        qdrantDeleteByDoc(userId, doc.getId());
        // 2. Delete chunks & document record in MySQL
        chunkMapper.delete(Wrappers.<AiChunk>lambdaQuery().eq(AiChunk::getDocId, doc.getId()));
        documentMapper.deleteById(doc.getId());
        refreshKbDocCount(doc.getKbId());
        invalidateSearchCache(userId, doc.getKbId());
        // 3. Delete physical uploaded file
        deleteFileQuietly(doc.getStoragePath());
        log.info("Document deleted cleanly (Qdrant + MySQL + Disk): docId={}, filename={}", doc.getId(), doc.getFilename());
    }

    // ==================== Hybrid Search (Qdrant Vector + MySQL Lexical + RRF) ====================

    public List<HybridSearchFusion.FusedHit> search(Long userId, List<Long> kbIds, String query,
                                                    int topK, double scoreThreshold, String mode) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        String effectiveMode = (mode == null || mode.isBlank()) ? "HYBRID_RERANK" : mode.trim().toUpperCase();
        int safeTopK = Math.max(1, Math.min(MAX_TOP_K, topK));

        if (semanticSearchCache != null) {
            var cached = semanticSearchCache.lookup(userId, kbIds, query, topK, scoreThreshold, effectiveMode);
            if (cached.isPresent()) {
                return cached.get().hits();
            }
        }

        long startNs = System.nanoTime();
        try {
            int candidateK = Math.min(MAX_TOP_K, Math.max(safeTopK * 3, 12));

            boolean needVector = !"KEYWORD".equals(effectiveMode);
            boolean needLexical = !"VECTOR".equals(effectiveMode);

            List<HybridSearchFusion.RankedItem> vectorItems;
            List<HybridSearchFusion.RankedItem> lexicalItems;
            if (needVector && needLexical) {
                // Parallel Stage-1 recall: overlap MySQL lexical search behind Qdrant/Embedding RTT
                CompletableFuture<List<HybridSearchFusion.RankedItem>> vecFuture =
                        CompletableFuture.supplyAsync(() -> searchVector(userId, kbIds, query, candidateK, scoreThreshold), ragRetrievalExecutor);
                CompletableFuture<List<HybridSearchFusion.RankedItem>> lexFuture =
                        CompletableFuture.supplyAsync(() -> searchLexical(userId, kbIds, query, candidateK), ragRetrievalExecutor);
                vectorItems = unwrapFuture(vecFuture, VECTOR_TIMEOUT_MS, "vector");
                lexicalItems = unwrapFuture(lexFuture, LEXICAL_TIMEOUT_MS, "keyword");
            } else {
                vectorItems = needVector ? searchVector(userId, kbIds, query, candidateK, scoreThreshold) : List.of();
                lexicalItems = needLexical ? searchLexical(userId, kbIds, query, candidateK) : List.of();
            }

            List<HybridSearchFusion.FusedHit> result;
            if ("VECTOR".equals(effectiveMode)) {
                result = vectorItems.stream().limit(safeTopK)
                        .map(v -> new HybridSearchFusion.FusedHit(
                                v.getDocId(), v.getKbId(), v.getFilename(), v.getChunkIndex(),
                                v.getContent(), Math.round(v.getScore() * 10000.0) / 10000.0, 0.0, "vector"))
                        .toList();
            } else if ("HYBRID_RERANK".equals(effectiveMode)) {
                List<HybridSearchFusion.FusedHit> stage1 = hybridFusion.fuse(vectorItems, lexicalItems, Math.max(safeTopK * 2, 10));
                result = rerankService.rerank(query, stage1, safeTopK);
            } else {
                result = hybridFusion.fuse(vectorItems, lexicalItems, safeTopK);
            }
            if (semanticSearchCache != null) {
                semanticSearchCache.put(userId, kbIds, query, topK, scoreThreshold, effectiveMode, result);
            }
            return result;
        } finally {
            if (meterRegistry != null) {
                meterRegistry.timer("agent.rag.search.duration", "mode", effectiveMode)
                        .record(System.nanoTime() - startNs, java.util.concurrent.TimeUnit.NANOSECONDS);
            }
        }
    }

    private List<HybridSearchFusion.RankedItem> searchVector(Long userId, List<Long> kbIds, String query,
                                                             int candidateK, double scoreThreshold) {
        List<Double> qVec = embeddingService.embedQuery(query);
        List<QdrantClientService.VectorHit> vHits = qdrantClient.search(qVec, userId, kbIds, candidateK, scoreThreshold);
        return vHits.stream()
                .map(h -> new HybridSearchFusion.RankedItem(
                        h.getDocId() + ":" + h.getChunkIndex(),
                        h.getDocId(), h.getKbId(), h.getFilename(),
                        h.getChunkIndex(), h.getContent(), h.getScore()))
                .toList();
    }

    private List<HybridSearchFusion.RankedItem> unwrapFuture(CompletableFuture<List<HybridSearchFusion.RankedItem>> future,
                                                                  long timeoutMs, String label) {
        try {
            List<HybridSearchFusion.RankedItem> result = future.get(timeoutMs, TimeUnit.MILLISECONDS);
            return result == null ? List.of() : result;
        } catch (TimeoutException te) {
            future.cancel(true);
            log.warn("RAG {} recall timed out after {}ms, degrading to empty result", label, timeoutMs);
            return List.of();
        } catch (ExecutionException ee) {
            Throwable cause = ee.getCause() != null ? ee.getCause() : ee;
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            throw new BusinessException(ErrorCode.RAG_ERROR, "并发混合检索失败: " + cause.getMessage(), cause);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new BusinessException(ErrorCode.RAG_ERROR, "检索被中断", ie);
        }
    }

    private List<HybridSearchFusion.RankedItem> searchLexical(Long userId, List<Long> kbIds, String query, int limit) {
        List<String> terms = extractTerms(query);
        if (terms.isEmpty()) return List.of();

        var wrapper = Wrappers.<AiChunk>lambdaQuery().eq(AiChunk::getUserId, userId);
        if (kbIds != null && !kbIds.isEmpty()) {
            wrapper.in(AiChunk::getKbId, kbIds);
        }
        wrapper.and(w -> {
            for (int i = 0; i < terms.size(); i++) {
                if (i > 0) w.or();
                w.like(AiChunk::getContent, likeEscape(terms.get(i)));
            }
        });
        wrapper.last("LIMIT " + Math.min(limit * 3, 40));

        List<AiChunk> candidates = chunkMapper.selectList(wrapper);
        if (candidates.isEmpty()) return List.of();

        Set<Long> docIds = candidates.stream().map(AiChunk::getDocId).collect(Collectors.toSet());
        Map<Long, String> docNames = documentMapper.selectByIds(docIds).stream()
                .collect(Collectors.toMap(AiDocument::getId, AiDocument::getFilename, (a, b) -> a));

        return candidates.stream()
                .map(c -> {
                    String lower = c.getContent().toLowerCase();
                    long matched = terms.stream().filter(t -> lower.contains(t.toLowerCase())).count();
                    double score = (double) matched / terms.size();
                    return new HybridSearchFusion.RankedItem(
                            c.getDocId() + ":" + c.getChunkIndex(),
                            c.getDocId(), c.getKbId(),
                            docNames.getOrDefault(c.getDocId(), "doc-" + c.getDocId()),
                            c.getChunkIndex(), c.getContent(), score);
                })
                .filter(i -> i.getScore() > 0)
                .sorted(Comparator.comparingDouble(HybridSearchFusion.RankedItem::getScore).reversed())
                .limit(limit)
                .toList();
    }

    /** Escape LIKE wildcards (% _ \) so literal query characters are not interpreted as wildcards. */
    private String likeEscape(String term) {
        return term.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private static final Set<String> STOPWORDS = Set.of(
            "什么", "如何", "为什么", "为何", "哪些", "多少", "是否", "怎么", "怎样", "以及", "或者", "可以",
            "通过", "进行", "用于", "时候", "如果", "相比", "之间", "分别", "常见", "核心", "主要", "作用",
            "特点", "原理", "机制", "方式", "手段", "方案", "场景", "问题", "区别", "联系", "概念", "含义",
            "需要", "必须", "容易", "引发", "导致", "实现", "解决", "保证", "防止", "防范", "应对", "权衡",
            "the", "what", "how", "why", "which", "when", "where", "is", "are", "was", "were", "in", "on", "of", "to", "for", "and", "or"
    );

    private List<String> extractTerms(String query) {
        String cleaned = query.replaceAll("[\\p{Punct}？！。，、：；“”‘’（）【】《》]", " ").trim();
        Set<String> terms = new LinkedHashSet<>();

        // 1. High-signal ASCII / technical tokens first (e.g. ConcurrentHashMap, CAS, HNSW, RRF, MVCC, JDK)
        var asciiMatcher = java.util.regex.Pattern.compile("[A-Za-z][A-Za-z0-9_+.-]{1,}").matcher(cleaned);
        while (asciiMatcher.find() && terms.size() < 6) {
            String t = asciiMatcher.group();
            if (!STOPWORDS.contains(t.toLowerCase())) {
                terms.add(t);
            }
        }

        // 2. Meaningful CJK keywords (filtering generic question stopwords)
        var cjkMatcher = java.util.regex.Pattern.compile("[\\u4E00-\\u9FFF]{2,}").matcher(cleaned);
        while (cjkMatcher.find() && terms.size() < 8) {
            String seg = cjkMatcher.group();
            if (seg.length() <= 4) {
                if (!STOPWORDS.contains(seg)) terms.add(seg);
            } else {
                // Sliding 2-char and 3-char meaningful sub-terms excluding stopwords
                for (int i = 0; i <= seg.length() - 2 && terms.size() < 8; i += 2) {
                    String bi = seg.substring(i, i + 2);
                    if (!STOPWORDS.contains(bi) && !bi.contains("的") && !bi.contains("是")
                            && !bi.contains("在") && !bi.contains("和") && !bi.contains("与")
                            && !bi.contains("会") && !bi.contains("能") && !bi.contains("下")
                            && !bi.contains("时") && !bi.contains("中")) {
                        terms.add(bi);
                    }
                }
            }
        }
        return new ArrayList<>(terms);
    }

    private void invalidateSearchCache(Long userId, Long kbId) {
        if (semanticSearchCache != null) {
            semanticSearchCache.invalidateKb(userId, kbId);
        }
    }

    private AiKnowledgeBase requireOwnedKb(Long userId, Long kbId) {
        AiKnowledgeBase kb = kbMapper.selectById(kbId);
        if (kb == null) throw new BusinessException(ErrorCode.NOT_FOUND, "知识库不存在");
        if (!kb.getUserId().equals(userId)) throw new BusinessException(ErrorCode.FORBIDDEN, "无权访问该知识库");
        return kb;
    }

    private AiDocument requireOwnedDoc(Long userId, Long docId) {
        AiDocument doc = documentMapper.selectById(docId);
        if (doc == null) throw new BusinessException(ErrorCode.NOT_FOUND, "文档不存在");
        if (!doc.getUserId().equals(userId)) throw new BusinessException(ErrorCode.FORBIDDEN, "无权访问该文档");
        return doc;
    }

    private void refreshKbDocCount(Long kbId) {
        Long cnt = documentMapper.selectCount(Wrappers.<AiDocument>lambdaQuery()
                .eq(AiDocument::getKbId, kbId)
                .eq(AiDocument::getStatus, ST_COMPLETED));
        AiKnowledgeBase patch = new AiKnowledgeBase();
        patch.setId(kbId);
        patch.setDocCount(cnt == null ? 0 : cnt.intValue());
        kbMapper.updateById(patch);
    }

    private void deleteFileQuietly(String storagePath) {
        if (storagePath == null || storagePath.isBlank()) return;
        try {
            Files.deleteIfExists(Path.of(storagePath));
        } catch (Exception e) {
            log.warn("Failed to delete disk file {}: {}", storagePath, e.getMessage());
        }
    }

    @Data
    public static class SaveKbReq {
        @NotBlank(message = "知识库名称不能为空")
        @Size(max = 100, message = "知识库名称最长 100 字符")
        private String name;
        @Size(max = 300, message = "描述最长 300 字符")
        private String description;
        private Integer chunkSize;
        private Integer chunkOverlap;
    }
}
