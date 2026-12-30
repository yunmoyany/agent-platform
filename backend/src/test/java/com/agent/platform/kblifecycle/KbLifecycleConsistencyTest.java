package com.agent.platform.kblifecycle;

import com.agent.platform.common.BusinessException;
import com.agent.platform.entity.AiChunk;
import com.agent.platform.entity.AiDocument;
import com.agent.platform.entity.AiKnowledgeBase;
import com.agent.platform.mapper.ChunkMapper;
import com.agent.platform.mapper.DocumentMapper;
import com.agent.platform.mapper.KnowledgeBaseMapper;
import com.agent.platform.service.DocumentParserService;
import com.agent.platform.service.HybridSearchFusion;
import com.agent.platform.service.KnowledgeBaseService;
import com.agent.platform.service.QdrantClientService;
import com.agent.platform.service.QwenEmbeddingService;
import com.agent.platform.service.QwenRerankService;
import com.agent.platform.service.SemanticSearchCache;
import com.agent.platform.service.TextChunker;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;

/**
 * Lifecycle consistency audit: delete-doc/delete-KB vector + DB + cache cleanup,
 * rebuild-index deterministic point ids, and async failure state convergence.
 */
class KbLifecycleConsistencyTest {

    private final KnowledgeBaseMapper kbMapper = mock(KnowledgeBaseMapper.class);
    private final DocumentMapper documentMapper = mock(DocumentMapper.class);
    private final ChunkMapper chunkMapper = mock(ChunkMapper.class);
    private final DocumentParserService parserService = mock(DocumentParserService.class);
    private final TextChunker textChunker = new TextChunker();
    private final QwenEmbeddingService embeddingService = mock(QwenEmbeddingService.class);
    private final QwenRerankService rerankService = mock(QwenRerankService.class);
    private final QdrantClientService qdrantClient = mock(QdrantClientService.class);
    private final SemanticSearchCache cache = mock(SemanticSearchCache.class);
    private final HybridSearchFusion fusion = new HybridSearchFusion();
    private final KnowledgeBaseService self = mock(KnowledgeBaseService.class);

    @BeforeAll
    static void initMybatisPlusLambdaCache() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiDocument.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiKnowledgeBase.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiChunk.class);
    }

    private KnowledgeBaseService newService(QdrantClientService qdrant, SemanticSearchCache semanticCache) {
        return new KnowledgeBaseService(kbMapper, documentMapper, chunkMapper, parserService, textChunker,
                embeddingService, rerankService, qdrant, fusion, null, new ThreadPoolTaskExecutor(), self, semanticCache);
    }

    private AiDocument sampleDoc(Long docId, Long userId, Long kbId, String status, Path file) {
        AiDocument doc = new AiDocument();
        doc.setId(docId);
        doc.setUserId(userId);
        doc.setKbId(kbId);
        doc.setFileType("txt");
        doc.setFilename("a.txt");
        doc.setStatus(status);
        doc.setStoragePath(file == null ? "a.txt" : file.toString());
        return doc;
    }

    @Test
    void deleteDocumentRemovesVectorsChunksAndInvalidatesCache(@TempDir Path tempDir) {
        Path file = tempDir.resolve("a.txt");
        assertDoesNotThrow(() -> java.nio.file.Files.writeString(file, "x"));
        AiDocument doc = sampleDoc(100L, 7L, 42L, "COMPLETED", file);
        when(documentMapper.selectById(100L)).thenReturn(doc);
        when(documentMapper.selectCount(any())).thenReturn(0L);

        newService(qdrantClient, cache).deleteDocument(7L, 100L);

        // 1. Qdrant vectors for this doc must be removed (no ghost recall)
        verify(qdrantClient).deleteByDocId(7L, 100L);
        // 2. MySQL chunks + document row removed
        verify(chunkMapper).delete(any());
        verify(documentMapper).deleteById(100L);
        // 3. Semantic cache bucket for this KB invalidated
        verify(cache).invalidateKb(7L, 42L);
    }

    @Test
    void deleteKbRemovesVectorsDocumentsAndInvalidatesCache(@TempDir Path tempDir) {
        Path file = tempDir.resolve("a.txt");
        assertDoesNotThrow(() -> java.nio.file.Files.writeString(file, "x"));
        AiKnowledgeBase kb = new AiKnowledgeBase();
        kb.setId(42L);
        kb.setUserId(7L);
        AiDocument doc = sampleDoc(100L, 7L, 42L, "COMPLETED", file);
        when(kbMapper.selectById(42L)).thenReturn(kb);
        when(documentMapper.selectList(any())).thenReturn(List.of(doc));

        newService(qdrantClient, cache).deleteKb(7L, 42L);

        verify(qdrantClient).deleteByKbId(7L, 42L);
        verify(chunkMapper).delete(any());
        verify(documentMapper).delete(any());
        verify(kbMapper).deleteById(42L);
        verify(cache).invalidateKb(7L, 42L);
    }

    @Test
    void deleteDocumentIsNullSafeWhenQdrantClientAndCacheAbsent() {
        AiDocument doc = sampleDoc(100L, 7L, 42L, "COMPLETED", null);
        when(documentMapper.selectById(100L)).thenReturn(doc);
        when(documentMapper.selectCount(any())).thenReturn(0L);

        // Both optional collaborators null: must not NPE.
        KnowledgeBaseService legacy = newService(null, null);
        assertDoesNotThrow(() -> legacy.deleteDocument(7L, 100L));
        verifyNoInteractions(qdrantClient);
    }

    @Test
    void deleteKbIsNullSafeWhenQdrantClientAndCacheAbsent() {
        AiKnowledgeBase kb = new AiKnowledgeBase();
        kb.setId(42L);
        kb.setUserId(7L);
        when(kbMapper.selectById(42L)).thenReturn(kb);
        when(documentMapper.selectList(any())).thenReturn(List.of());

        KnowledgeBaseService legacy = newService(null, null);
        assertDoesNotThrow(() -> legacy.deleteKb(7L, 42L));
        verifyNoInteractions(qdrantClient);
    }

    @Test
    void claimStageFailureConvergesDocToFailedAndDoesNotEscape() {
        AiDocument doc = sampleDoc(5L, 7L, 42L, "PENDING", null);
        when(documentMapper.selectById(5L)).thenReturn(doc);
        // CAS claim itself throws (DB unreachable mid-claim)
        when(documentMapper.update(any(), any())).thenThrow(new RuntimeException("claim-db-down"));

        KnowledgeBaseService service = newService(qdrantClient, cache);
        // Must not escape the async thread; the row must still converge to a failed terminal state.
        assertDoesNotThrow(() -> service.processDocumentAsync(5L, 450, 80, 0L));

        verify(documentMapper).updateById(argThat((AiDocument d) ->
                Long.valueOf(5L).equals(d.getId()) && "FAILED".equals(d.getStatus())));
        verify(cache).invalidateKb(7L, 42L);
    }

    @Test
    void parseFailureMarksDocFailedAndInvalidatesCache() throws Exception {
        AiDocument doc = sampleDoc(5L, 7L, 42L, "PENDING", null);
        when(documentMapper.selectById(5L)).thenReturn(doc);
        when(documentMapper.update(any(), any())).thenReturn(1);
        when(parserService.parseText(any(), any())).thenThrow(new BusinessException(
                com.agent.platform.common.ErrorCode.RAG_ERROR, "parse-boom"));

        newService(qdrantClient, cache).processDocumentAsync(5L, 450, 80, 0L);

        verify(documentMapper).updateById(argThat((AiDocument d) ->
                Long.valueOf(5L).equals(d.getId()) && "FAILED".equals(d.getStatus())));
        verify(cache).invalidateKb(7L, 42L);
    }

    @Test
    void reIngestionUsesDeterministicStablePointIds() throws Exception {
        AiDocument doc = sampleDoc(5L, 7L, 42L, "PENDING", null);
        when(documentMapper.selectById(5L)).thenReturn(doc);
        when(documentMapper.update(any(), any())).thenReturn(1);
        when(parserService.parseText(any(), any())).thenReturn("hello world content");
        when(embeddingService.embedBatch(anyList())).thenReturn(List.of(List.of(0.1, 0.2)));

        newService(qdrantClient, cache).processDocumentAsync(5L, 450, 80, 0L);

        @SuppressWarnings("unchecked")
        org.mockito.ArgumentCaptor<List<QdrantClientService.QdrantPoint>> pointCaptor =
                org.mockito.ArgumentCaptor.forClass(List.class);
        verify(qdrantClient).upsertPoints(pointCaptor.capture());
        List<QdrantClientService.QdrantPoint> points = pointCaptor.getValue();
        assertEquals(1, points.size());
        String expectedId = UUID.nameUUIDFromBytes(
                ("kb:42:doc:5:chunk:0").getBytes(StandardCharsets.UTF_8)).toString();
        assertEquals(expectedId, points.get(0).getId());

        @SuppressWarnings("unchecked")
        org.mockito.ArgumentCaptor<List<AiChunk>> rowCaptor = org.mockito.ArgumentCaptor.forClass(List.class);
        verify(chunkMapper).insert(rowCaptor.capture());
        List<AiChunk> rows = rowCaptor.getValue();
        assertEquals(1, rows.size());
        assertEquals(expectedId, rows.get(0).getPointId());
    }

    @Test
    void retryRejectsProcessingAndCleansPreviousVectorsFirst(@TempDir Path tempDir) throws Exception {
        Path file = tempDir.resolve("a.txt");
        java.nio.file.Files.writeString(file, "x");
        AiKnowledgeBase kb = new AiKnowledgeBase();
        kb.setId(42L);
        kb.setUserId(7L);
        kb.setChunkSize(450);
        kb.setChunkOverlap(80);
        when(kbMapper.selectById(42L)).thenReturn(kb);

        AiDocument processing = sampleDoc(9L, 7L, 42L, "PROCESSING", file);
        when(documentMapper.selectById(9L)).thenReturn(processing);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> newService(qdrantClient, cache).retryDocument(7L, 9L));
        assertEquals("CONFLICT", ex.getErrorCode().name());
        verifyNoInteractions(qdrantClient);
        verify(chunkMapper, never()).delete(any());
    }
}
