package com.agent.platform.ragfusion;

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
import com.agent.platform.service.QdrantClientService.VectorHit;
import com.agent.platform.service.TextChunker;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 检索入口的极端 topK / 空结果降级 / 异常分数边界测试。
 *
 * <p>全部依赖 mock，不触达真实 Qdrant / MySQL / Embedding 上游。覆盖：</p>
 * <ul>
 *   <li>topK=0 / -1 / Integer.MAX_VALUE 安全钳制，不抛非业务异常，候选条数不超上限 15；</li>
 *   <li>向量路超时返回空时降级使用词法结果；两路皆空返回空；</li>
 *   <li>NaN 阈值不导致崩溃；VECTOR / KEYWORD 单路模式只走对应通道。</li>
 * </ul>
 */
class RagSearchBoundaryTest {

    @BeforeAll
    static void initMybatisPlusCache() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiChunk.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiDocument.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiKnowledgeBase.class);
    }

    private KnowledgeBaseService newService(KnowledgeBaseMapper kbMapper, DocumentMapper documentMapper,
                                            ChunkMapper chunkMapper, QwenEmbeddingService embedding,
                                            QwenRerankService rerank, QdrantClientService qdrant) {
        return new KnowledgeBaseService(kbMapper, documentMapper, chunkMapper,
                mock(DocumentParserService.class), new TextChunker(), embedding, rerank, qdrant,
                new HybridSearchFusion(), new SimpleMeterRegistry(), Runnable::run, null);
    }

    private AiChunk chunk(long docId, long kbId, int index, String content) {
        AiChunk c = new AiChunk();
        c.setId(100L + index);
        c.setDocId(docId);
        c.setKbId(kbId);
        c.setUserId(1L);
        c.setChunkIndex(index);
        c.setContent(content);
        return c;
    }

    private AiDocument doc(long id, long kbId, String filename) {
        AiDocument d = new AiDocument();
        d.setId(id);
        d.setKbId(kbId);
        d.setUserId(1L);
        d.setFilename(filename);
        return d;
    }

    private KnowledgeBaseService serviceWith(List<VectorHit> vectorHits, List<AiChunk> lexicalChunks,
                                             List<AiDocument> docs) {
        KnowledgeBaseMapper kbMapper = mock(KnowledgeBaseMapper.class);
        DocumentMapper documentMapper = mock(DocumentMapper.class);
        ChunkMapper chunkMapper = mock(ChunkMapper.class);
        QwenEmbeddingService embedding = mock(QwenEmbeddingService.class);
        QwenRerankService rerank = mock(QwenRerankService.class);
        QdrantClientService qdrant = mock(QdrantClientService.class);

        lenient().when(embedding.embedQuery(anyString())).thenReturn(List.of(0.1, 0.2));
        lenient().when(qdrant.search(anyList(), anyLong(), anyList(), anyInt(), anyDouble())).thenReturn(vectorHits);
        lenient().when(chunkMapper.selectList(any())).thenReturn(lexicalChunks);
        lenient().when(documentMapper.selectByIds(anyCollection())).thenReturn(docs);
        // 重排不可用时原样透传 Stage-1 融合结果，便于断言降级契约
        lenient().when(rerank.rerank(anyString(), anyList(), anyInt())).thenAnswer(inv -> inv.getArgument(1));

        return newService(kbMapper, documentMapper, chunkMapper, embedding, rerank, qdrant);
    }

    @Test
    @DisplayName("topK=0 / -1 / MAX_VALUE 安全钳制，结果条数 ≤15，向量候选条数不超 15")
    void extremeTopKIsClampedWithoutException() {
        KnowledgeBaseService service = serviceWith(List.of(), List.of(), List.of());

        for (int topK : new int[]{0, -1, Integer.MAX_VALUE}) {
            assertDoesNotThrow(() -> {
                var hits = service.search(1L, List.of(9L), "ConcurrentHashMap 原理", topK, 0.35, "HYBRID_RERANK");
                assertNotNull(hits);
                assertTrue(hits.size() <= 15, "结果条数不得超过 15，实际=" + hits.size());
            });
        }

        QdrantClientService qdrant = mock(QdrantClientService.class);
        // 单独校验 MAX_VALUE 下发的向量候选条数钳制
        KnowledgeBaseMapper kbMapper = mock(KnowledgeBaseMapper.class);
        DocumentMapper documentMapper = mock(DocumentMapper.class);
        ChunkMapper chunkMapper = mock(ChunkMapper.class);
        QwenEmbeddingService embedding = mock(QwenEmbeddingService.class);
        QwenRerankService rerank = mock(QwenRerankService.class);
        lenient().when(embedding.embedQuery(anyString())).thenReturn(List.of(0.1, 0.2));
        lenient().when(qdrant.search(anyList(), anyLong(), anyList(), anyInt(), anyDouble())).thenReturn(List.of());
        lenient().when(chunkMapper.selectList(any())).thenReturn(List.of());
        lenient().when(rerank.rerank(anyString(), anyList(), anyInt())).thenAnswer(inv -> inv.getArgument(1));
        KnowledgeBaseService svc = newService(kbMapper, documentMapper, chunkMapper, embedding, rerank, qdrant);

        svc.search(1L, List.of(9L), "ConcurrentHashMap 原理", Integer.MAX_VALUE, 0.35, "HYBRID_RERANK");

        ArgumentCaptor<Integer> captor = ArgumentCaptor.forClass(Integer.class);
        verify(qdrant).search(anyList(), eq(1L), anyList(), captor.capture(), anyDouble());
        assertTrue(captor.getValue() <= 15, "向量候选条数必须钳制到 ≤15，实际=" + captor.getValue());
    }

    @Test
    @DisplayName("向量路返回空时降级使用词法结果（词法命中仍出现在融合结果中）")
    void emptyVectorRouteFallsBackToLexical() {
        AiChunk lexicalChunk = chunk(1L, 9L, 0, "ConcurrentHashMap 原理 笔记");
        KnowledgeBaseService service = serviceWith(List.of(), List.of(lexicalChunk), List.of(doc(1L, 9L, "kb-doc.md")));

        var hits = service.search(1L, List.of(9L), "ConcurrentHashMap 原理", 5, 0.35, "HYBRID_RERANK");

        assertEquals(1, hits.size());
        assertEquals(1L, hits.get(0).getDocId());
        assertEquals("kb-doc.md", hits.get(0).getFilename());
    }

    @Test
    @DisplayName("两路皆空时返回空列表")
    void bothRoutesEmptyReturnEmpty() {
        KnowledgeBaseService service = serviceWith(List.of(), List.of(), List.of());

        var hits = service.search(1L, List.of(9L), "ConcurrentHashMap 原理", 5, 0.35, "HYBRID_RERANK");

        assertTrue(hits.isEmpty());
    }

    @Test
    @DisplayName("NaN 相关度阈值不导致检索崩溃（阈值门控为 >0，NaN 不参与过滤）")
    void nanScoreThresholdDoesNotThrow() {
        AiChunk lexicalChunk = chunk(1L, 9L, 0, "ConcurrentHashMap 原理 笔记");
        KnowledgeBaseService service = serviceWith(List.of(), List.of(lexicalChunk), List.of(doc(1L, 9L, "kb-doc.md")));

        assertDoesNotThrow(() -> {
            var hits = service.search(1L, List.of(9L), "ConcurrentHashMap 原理", 5, Double.NaN, "HYBRID_RERANK");
            assertNotNull(hits);
        });
    }

    @Test
    @DisplayName("VECTOR 模式只返回向量路结果，不触碰词法库")
    void vectorModeOnlyUsesVectorRoute() {
        VectorHit hit = new VectorHit("pt-1", 7L, 9L, "vec.md", 0, "vector chunk", 0.91);
        KnowledgeBaseService service = serviceWith(List.of(hit), List.of(), List.of());

        var hits = service.search(1L, List.of(9L), "ConcurrentHashMap 原理", 5, 0.35, "VECTOR");

        assertEquals(1, hits.size());
        assertEquals(7L, hits.get(0).getDocId());
        assertEquals("vector", hits.get(0).getSource());
    }

    @Test
    @DisplayName("KEYWORD 模式只走词法路，不调用向量检索")
    void keywordModeOnlyUsesLexicalRoute() {
        KnowledgeBaseMapper kbMapper = mock(KnowledgeBaseMapper.class);
        DocumentMapper documentMapper = mock(DocumentMapper.class);
        ChunkMapper chunkMapper = mock(ChunkMapper.class);
        QwenEmbeddingService embedding = mock(QwenEmbeddingService.class);
        QwenRerankService rerank = mock(QwenRerankService.class);
        QdrantClientService qdrant = mock(QdrantClientService.class);

        AiChunk lexicalChunk = chunk(2L, 9L, 0, "ConcurrentHashMap 原理 笔记");
        lenient().when(chunkMapper.selectList(any())).thenReturn(List.of(lexicalChunk));
        lenient().when(documentMapper.selectByIds(anyCollection())).thenReturn(List.of(doc(2L, 9L, "lex.md")));

        KnowledgeBaseService service = newService(kbMapper, documentMapper, chunkMapper, embedding, rerank, qdrant);

        var hits = service.search(1L, List.of(9L), "ConcurrentHashMap 原理", 5, 0.35, "KEYWORD");

        assertEquals(1, hits.size());
        assertEquals(2L, hits.get(0).getDocId());
        verifyNoInteractions(qdrant);
        verifyNoInteractions(embedding);
    }
}
