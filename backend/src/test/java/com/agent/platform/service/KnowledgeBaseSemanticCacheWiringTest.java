package com.agent.platform.service;

import com.agent.platform.entity.AiChunk;
import com.agent.platform.entity.AiDocument;
import com.agent.platform.entity.AiKnowledgeBase;
import com.agent.platform.mapper.ChunkMapper;
import com.agent.platform.mapper.DocumentMapper;
import com.agent.platform.mapper.KnowledgeBaseMapper;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class KnowledgeBaseSemanticCacheWiringTest {

    private final KnowledgeBaseMapper kbMapper = mock(KnowledgeBaseMapper.class);
    private final DocumentMapper documentMapper = mock(DocumentMapper.class);
    private final ChunkMapper chunkMapper = mock(ChunkMapper.class);
    private final DocumentParserService parserService = mock(DocumentParserService.class);
    private final QwenEmbeddingService embeddingService = mock(QwenEmbeddingService.class);
    private final QwenRerankService rerankService = mock(QwenRerankService.class);
    private final QdrantClientService qdrantClient = mock(QdrantClientService.class);
    private final KnowledgeBaseService self = mock(KnowledgeBaseService.class);
    private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();

    @BeforeAll
    static void initMybatisPlusCache() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiDocument.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiKnowledgeBase.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiChunk.class);
    }

    @BeforeEach
    void setUp() {
        lenient().when(embeddingService.embedQuery(anyString())).thenReturn(List.of(0.1, 0.2, 0.3));
        lenient().when(qdrantClient.search(anyList(), anyLong(), any(), anyInt(), anyDouble()))
                .thenReturn(List.of(new QdrantClientService.VectorHit(
                        "pt-1", 100L, 9L, "doc.txt", 0, "cached-chunk-content", 0.91)));
    }

    private SemanticSearchCache realCache() {
        return new SemanticSearchCache(embeddingService, meterRegistry, true,
                600L, 0.96d, 2000, 32, true);
    }

    private KnowledgeBaseService wiredService(SemanticSearchCache cache) {
        return new KnowledgeBaseService(kbMapper, documentMapper, chunkMapper, parserService,
                new TextChunker(), embeddingService, rerankService, qdrantClient, new HybridSearchFusion(),
                meterRegistry, Runnable::run, self, cache);
    }

    @Test
    void repeatQueryHitsSemanticCacheAndShortCircuitsVectorRecall() {
        KnowledgeBaseService service = wiredService(realCache());

        var first = service.search(1L, List.of(9L), "ConcurrentHashMap 原理", 5, 0.35, "vector");
        var second = service.search(1L, List.of(9L), "ConcurrentHashMap 原理", 5, 0.35, "VECTOR");

        assertEquals(1, first.size());
        assertEquals(1, second.size());
        assertEquals("cached-chunk-content", second.get(0).getContent());
        verify(qdrantClient, times(1)).search(anyList(), eq(1L), any(), anyInt(), anyDouble());
        assertTrue(meterRegistry.counter("agent.semantic.cache.requests", "result", "hit").count() >= 1.0);
    }

    @Test
    void semanticCacheIsIsolatedByTenantUserId() {
        KnowledgeBaseService service = wiredService(realCache());

        service.search(1L, List.of(9L), "tenant isolation query", 5, 0.35, "VECTOR");
        service.search(2L, List.of(9L), "tenant isolation query", 5, 0.35, "VECTOR");

        verify(qdrantClient, times(1)).search(anyList(), eq(1L), any(), anyInt(), anyDouble());
        verify(qdrantClient, times(1)).search(anyList(), eq(2L), any(), anyInt(), anyDouble());
    }

    @Test
    void deleteKbInvalidatesSpecificAndAllScopeCacheBuckets() {
        KnowledgeBaseService service = wiredService(realCache());
        AiKnowledgeBase kb = new AiKnowledgeBase();
        kb.setId(9L);
        kb.setUserId(1L);
        when(kbMapper.selectById(9L)).thenReturn(kb);

        service.search(1L, List.of(9L), "warm query", 5, 0.35, "VECTOR");
        service.search(1L, List.of(), "warm query", 5, 0.35, "VECTOR");
        verify(qdrantClient, times(2)).search(anyList(), eq(1L), any(), anyInt(), anyDouble());

        service.deleteKb(1L, 9L);

        service.search(1L, List.of(9L), "warm query", 5, 0.35, "VECTOR");
        service.search(1L, List.of(), "warm query", 5, 0.35, "VECTOR");
        verify(qdrantClient, times(4)).search(anyList(), eq(1L), any(), anyInt(), anyDouble());
    }

    @Test
    void deleteDocumentInvalidatesKnowledgeBaseCache() {
        KnowledgeBaseService service = wiredService(realCache());
        AiDocument doc = new AiDocument();
        doc.setId(100L);
        doc.setUserId(1L);
        doc.setKbId(9L);
        when(documentMapper.selectById(100L)).thenReturn(doc);

        service.search(1L, List.of(9L), "doc query", 5, 0.35, "VECTOR");
        service.deleteDocument(1L, 100L);
        service.search(1L, List.of(9L), "doc query", 5, 0.35, "VECTOR");

        verify(qdrantClient, times(2)).search(anyList(), eq(1L), any(), anyInt(), anyDouble());
    }

    @Test
    void failedIngestionPersistsFailedIdAndInvalidatesCache() throws Exception {
        KnowledgeBaseService service = wiredService(realCache());
        AiDocument doc = new AiDocument();
        doc.setId(100L);
        doc.setUserId(1L);
        doc.setKbId(9L);
        doc.setFileType("txt");
        doc.setStoragePath(Path.of("missing-upload.txt").toString());
        doc.setStatus(KnowledgeBaseService.ST_PENDING);
        when(documentMapper.selectById(100L)).thenReturn(doc);
        when(documentMapper.update(any(), any())).thenReturn(1);
        when(parserService.parseText(any(), any())).thenThrow(new RuntimeException("parse-boom"));

        service.search(1L, List.of(9L), "ingestion cache query", 5, 0.35, "VECTOR");
        service.processDocumentAsync(100L, 450, 80, 1L);
        service.search(1L, List.of(9L), "ingestion cache query", 5, 0.35, "VECTOR");

        verify(documentMapper).updateById(argThat((AiDocument d) ->
                Long.valueOf(100L).equals(d.getId()) && KnowledgeBaseService.ST_FAILED.equals(d.getStatus())));
        verify(qdrantClient, times(2)).search(anyList(), eq(1L), any(), anyInt(), anyDouble());
    }

    @Test
    void recoverStuckDocumentsSetsRowIdAndInvalidatesCache() {
        KnowledgeBaseService service = wiredService(realCache());
        AiDocument stuck = new AiDocument();
        stuck.setId(55L);
        stuck.setUserId(1L);
        stuck.setKbId(9L);
        stuck.setStatus(KnowledgeBaseService.ST_PROCESSING);
        when(documentMapper.selectList(any())).thenReturn(List.of(stuck));

        service.search(1L, List.of(9L), "recovery cache query", 5, 0.35, "VECTOR");
        int recovered = service.recoverStuckDocuments();
        service.search(1L, List.of(9L), "recovery cache query", 5, 0.35, "VECTOR");

        assertEquals(1, recovered);
        verify(documentMapper).updateById(argThat((AiDocument d) ->
                Long.valueOf(55L).equals(d.getId()) && KnowledgeBaseService.ST_FAILED.equals(d.getStatus())));
        verify(qdrantClient, times(2)).search(anyList(), eq(1L), any(), anyInt(), anyDouble());
    }

    @Test
    void legacyTwelveArgConstructorWithNullCacheAndMeterDoesNotNpe() {
        KnowledgeBaseService legacy = new KnowledgeBaseService(kbMapper, documentMapper, chunkMapper,
                parserService, new TextChunker(), embeddingService, rerankService, qdrantClient,
                new HybridSearchFusion(), null, Runnable::run, self);

        var hits = legacy.search(1L, List.of(9L), "legacy ctor query", 5, 0.35, "VECTOR");
        assertEquals(1, hits.size());
        assertDoesNotThrow(() -> {
            AiDocument doc = new AiDocument();
            doc.setId(100L);
            doc.setUserId(1L);
            doc.setKbId(9L);
            when(documentMapper.selectById(100L)).thenReturn(doc);
            legacy.deleteDocument(1L, 100L);
        });
    }

    @Test
    void springAutowiredConstructorInjectsSemanticCacheWithoutCircularFailure() {
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            var bf = ctx.getDefaultListableBeanFactory();
            bf.registerSingleton("kbMapper", kbMapper);
            bf.registerSingleton("documentMapper", documentMapper);
            bf.registerSingleton("chunkMapper", chunkMapper);
            bf.registerSingleton("parserService", parserService);
            bf.registerSingleton("textChunker", new TextChunker());
            bf.registerSingleton("embeddingService", embeddingService);
            bf.registerSingleton("rerankService", rerankService);
            bf.registerSingleton("qdrantClient", qdrantClient);
            bf.registerSingleton("hybridFusion", new HybridSearchFusion());
            bf.registerSingleton("meterRegistry", meterRegistry);
            java.util.concurrent.Executor executor = Runnable::run;
            bf.registerSingleton("ragRetrievalExecutor", executor);
            SemanticSearchCache cache = realCache();
            bf.registerSingleton("semanticSearchCache", cache);

            ctx.register(KnowledgeBaseService.class);
            ctx.refresh();

            KnowledgeBaseService bean = ctx.getBean(KnowledgeBaseService.class);
            assertNotNull(bean);
            assertSame(cache, ReflectionTestUtils.getField(bean, "semanticSearchCache"));
        }
    }
}
