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
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Production-grade RAG Knowledge Base Service:
 *   - Multi-KB grouping with user isolation
 *   - Async document ingestion pipeline (PENDING -> PROCESSING -> COMPLETED/FAILED)
 *   - Multi-format parsing (TXT / MD / PDF / DOCX)
 *   - Qwen text-embedding-v3 (1024d) + Qdrant HNSW + MySQL Lexical Hybrid Search (RRF)
 *   - Clean cascading deletion (Qdrant vectors + MySQL chunks/doc + disk file)
 */
@Slf4j
@Service
public class KnowledgeBaseService {

    private final KnowledgeBaseMapper kbMapper;
    private final DocumentMapper documentMapper;
    private final ChunkMapper chunkMapper;
    private final DocumentParserService parserService;
    private final TextChunker textChunker;
    private final QwenEmbeddingService embeddingService;
    private final QdrantClientService qdrantClient;
    private final HybridSearchFusion hybridFusion;
    private final KnowledgeBaseService self;

    @Value("${app.kb.upload-dir:./data/kb/uploads}")
    private String uploadDir;

    @Value("${app.kb.default-chunk-size:450}")
    private int defaultChunkSize;

    @Value("${app.kb.default-chunk-overlap:80}")
    private int defaultChunkOverlap;

    public KnowledgeBaseService(KnowledgeBaseMapper kbMapper,
                                DocumentMapper documentMapper,
                                ChunkMapper chunkMapper,
                                DocumentParserService parserService,
                                TextChunker textChunker,
                                QwenEmbeddingService embeddingService,
                                QdrantClientService qdrantClient,
                                HybridSearchFusion hybridFusion,
                                @Lazy KnowledgeBaseService self) {
        this.kbMapper = kbMapper;
        this.documentMapper = documentMapper;
        this.chunkMapper = chunkMapper;
        this.parserService = parserService;
        this.textChunker = textChunker;
        this.embeddingService = embeddingService;
        this.qdrantClient = qdrantClient;
        this.hybridFusion = hybridFusion;
        this.self = self;
    }

    // ==================== Knowledge Base CRUD ====================

    public List<AiKnowledgeBase> listKbs(Long userId) {
        return kbMapper.selectList(
                Wrappers.<AiKnowledgeBase>lambdaQuery()
                        .eq(AiKnowledgeBase::getUserId, userId)
                        .orderByDesc(AiKnowledgeBase::getId));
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
        // 1. Delete vectors in Qdrant
        qdrantClient.deleteByKbId(kb.getId());
        // 2. Delete chunks & documents in MySQL
        chunkMapper.delete(Wrappers.<AiChunk>lambdaQuery().eq(AiChunk::getKbId, kb.getId()));
        documentMapper.delete(Wrappers.<AiDocument>lambdaQuery().eq(AiDocument::getKbId, kb.getId()));
        kbMapper.deleteById(kb.getId());
        // 3. Delete uploaded files on disk
        for (AiDocument d : docs) {
            deleteFileQuietly(d.getStoragePath());
        }
    }

    // ==================== Document Upload & Async Ingestion ====================

    public AiDocument uploadDocument(Long userId, Long kbId, MultipartFile file) throws IOException {
        AiKnowledgeBase kb = requireOwnedKb(userId, kbId);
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
        doc.setStatus("PENDING");
        documentMapper.insert(doc);

        refreshKbDocCount(kb.getId());
        // Dispatch async ingestion via Spring proxy
        self.processDocumentAsync(doc.getId(), kb.getChunkSize(), kb.getChunkOverlap());
        return doc;
    }

    @Async("ragIngestionExecutor")
    public void processDocumentAsync(Long docId, int chunkSize, int chunkOverlap) {
        AiDocument doc = documentMapper.selectById(docId);
        if (doc == null) return;

        doc.setStatus("PROCESSING");
        doc.setErrorMessage(null);
        documentMapper.updateById(doc);

        try {
            String rawText = parserService.parseText(Path.of(doc.getStoragePath()), doc.getFileType());
            List<String> pieces = textChunker.chunk(rawText, chunkSize, chunkOverlap);
            if (pieces.isEmpty()) {
                throw new BusinessException(ErrorCode.RAG_ERROR, "文档内容为空，无法切分");
            }

            List<List<Double>> vectors = embeddingService.embedBatch(pieces);

            List<AiChunk> chunkRows = new ArrayList<>(pieces.size());
            List<QdrantClientService.QdrantPoint> qdrantPoints = new ArrayList<>(pieces.size());
            for (int i = 0; i < pieces.size(); i++) {
                String pointId = UUID.randomUUID().toString();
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

            qdrantClient.upsertPoints(qdrantPoints);
            chunkMapper.insert(chunkRows);

            doc.setChunkCount(pieces.size());
            doc.setStatus("COMPLETED");
            documentMapper.updateById(doc);
            log.info("Async RAG ingestion completed: docId={}, filename={}, chunks={}",
                    doc.getId(), doc.getFilename(), pieces.size());
        } catch (Exception e) {
            log.error("Async RAG ingestion failed for docId={}: {}", docId, e.getMessage(), e);
            doc.setStatus("FAILED");
            String msg = e.getMessage() == null ? "入库异常" : e.getMessage();
            doc.setErrorMessage(msg.length() > 480 ? msg.substring(0, 480) : msg);
            documentMapper.updateById(doc);
        }
    }

    public List<AiDocument> listDocuments(Long userId, Long kbId) {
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

    @Transactional(rollbackFor = Exception.class)
    public void deleteDocument(Long userId, Long docId) {
        AiDocument doc = requireOwnedDoc(userId, docId);
        // 1. Delete vectors from Qdrant
        qdrantClient.deleteByDocId(doc.getId());
        // 2. Delete chunks & document record in MySQL
        chunkMapper.delete(Wrappers.<AiChunk>lambdaQuery().eq(AiChunk::getDocId, doc.getId()));
        documentMapper.deleteById(doc.getId());
        refreshKbDocCount(doc.getKbId());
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
        String effectiveMode = (mode == null || mode.isBlank()) ? "HYBRID" : mode.trim().toUpperCase();
        int candidateK = Math.max(topK * 2, 10);

        List<HybridSearchFusion.RankedItem> vectorItems = List.of();
        if (!"KEYWORD".equals(effectiveMode)) {
            List<Double> qVec = embeddingService.embedQuery(query);
            List<QdrantClientService.VectorHit> vHits = qdrantClient.search(qVec, userId, kbIds, candidateK, scoreThreshold);
            vectorItems = vHits.stream()
                    .map(h -> new HybridSearchFusion.RankedItem(
                            h.getDocId() + ":" + h.getChunkIndex(),
                            h.getDocId(), h.getKbId(), h.getFilename(),
                            h.getChunkIndex(), h.getContent(), h.getScore()))
                    .toList();
        }

        List<HybridSearchFusion.RankedItem> lexicalItems = List.of();
        if (!"VECTOR".equals(effectiveMode)) {
            lexicalItems = searchLexical(userId, kbIds, query, candidateK);
        }

        if ("VECTOR".equals(effectiveMode)) {
            return vectorItems.stream().limit(topK)
                    .map(v -> new HybridSearchFusion.FusedHit(
                            v.getDocId(), v.getKbId(), v.getFilename(), v.getChunkIndex(),
                            v.getContent(), Math.round(v.getScore() * 10000.0) / 10000.0, 0.0, "vector"))
                    .toList();
        }
        return hybridFusion.fuse(vectorItems, lexicalItems, topK);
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
                w.like(AiChunk::getContent, terms.get(i));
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

    private List<String> extractTerms(String query) {
        String cleaned = query.replaceAll("[\\p{Punct}？！。，、：；“”‘’（）【】《》]", " ").trim();
        Set<String> terms = new LinkedHashSet<>();
        for (String tok : cleaned.split("\\s+")) {
            if (tok.length() >= 2) {
                terms.add(tok);
                // Extract 2-char Chinese bigrams for long CJK phrases without spaces
                if (tok.length() > 4 && tok.codePoints().anyMatch(cp -> cp >= 0x4E00 && cp <= 0x9FFF)) {
                    for (int i = 0; i <= tok.length() - 2 && terms.size() < 8; i += 2) {
                        terms.add(tok.substring(i, i + 2));
                    }
                }
            }
            if (terms.size() >= 8) break;
        }
        if (terms.isEmpty() && !cleaned.isEmpty()) {
            terms.add(cleaned);
        }
        return new ArrayList<>(terms);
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
        Long cnt = documentMapper.selectCount(Wrappers.<AiDocument>lambdaQuery().eq(AiDocument::getKbId, kbId));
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
        private String name;
        private String description;
        private Integer chunkSize;
        private Integer chunkOverlap;
    }
}
