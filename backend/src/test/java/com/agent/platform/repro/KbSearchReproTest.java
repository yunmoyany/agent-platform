package com.agent.platform.repro;

import com.agent.platform.common.BusinessException;
import com.agent.platform.entity.AiChunk;
import com.agent.platform.entity.AiDocument;
import com.agent.platform.mapper.ChunkMapper;
import com.agent.platform.mapper.DocumentMapper;
import com.agent.platform.mapper.KnowledgeBaseMapper;
import com.agent.platform.service.DocumentParserService;
import com.agent.platform.service.HybridSearchFusion;
import com.agent.platform.service.KnowledgeBaseService;
import com.agent.platform.service.QdrantClientService;
import com.agent.platform.service.QwenEmbeddingService;
import com.agent.platform.service.QwenRerankService;
import com.agent.platform.service.TextChunker;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * 对抗性回归测试：知识库检索的 topK 边界钳制、文档列表归属校验与 RRF 展示分契约。
 *
 * <p>对应审计报告：</p>
 * <ul>
 *   <li>security-data.md B18 / rag-kb.md KB-06：HTTP 直连检索接口的 topK 无上限，候选集被放大后
 *       同步放大向量召回、词法召回与 embedding 压力，应像评测链路那样钳制到合理区间（1–15）。</li>
 *   <li>rag-kb.md KB-18：listDocuments 传入他人 kbId 时应先校验 KB 归属，不能只靠 user_id 条件兜底。</li>
 *   <li>rag-kb.md KB-20：RRF 展示分在向量命中但余弦分 ≤ 0 时，不应错误回退到词法分支计分。</li>
 * </ul>
 *
 * <p>黑盒观测点：检索链路全部依赖 mock，embedding/Qdrant/MySQL 均不触达真实外部；
 * 通过 ArgumentCaptor 捕获传给 Qdrant 的候选条数。</p>
 */
@Timeout(value = 20)
class KbSearchReproTest {

    @BeforeAll
    static void initMybatisPlusCache() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""),
                AiChunk.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""),
                AiDocument.class);
    }

    private KnowledgeBaseService newService(KnowledgeBaseMapper kbMapper,
                                           DocumentMapper documentMapper,
                                           ChunkMapper chunkMapper) {
        return new KnowledgeBaseService(
                kbMapper, documentMapper, chunkMapper,
                mock(DocumentParserService.class), mock(TextChunker.class),
                mock(QwenEmbeddingService.class), mock(QwenRerankService.class),
                mock(QdrantClientService.class), new HybridSearchFusion(),
                new SimpleMeterRegistry(), Runnable::run, null);
    }

    /**
     * B18 / KB-06：topK=100 时，下发给向量检索的候选条数必须被钳制到上限（与评测链路一致的 15），
     * 不得按 topK*3 放大成 300。
     */
    @Test
    @DisplayName("B18: 超大 topK 必须钳制候选条数上限")
    void largeTopKMustBeClampedBeforeVectorRecall() {
        KnowledgeBaseMapper kbMapper = mock(KnowledgeBaseMapper.class);
        DocumentMapper documentMapper = mock(DocumentMapper.class);
        ChunkMapper chunkMapper = mock(ChunkMapper.class);

        QwenEmbeddingService embeddingService = mock(QwenEmbeddingService.class);
        QwenRerankService rerankService = mock(QwenRerankService.class);
        QdrantClientService qdrantClient = mock(QdrantClientService.class);

        KnowledgeBaseService service = new KnowledgeBaseService(
                kbMapper, documentMapper, chunkMapper,
                mock(DocumentParserService.class), mock(TextChunker.class),
                embeddingService, rerankService, qdrantClient, new HybridSearchFusion(),
                new SimpleMeterRegistry(), Runnable::run, null);

        when(embeddingService.embedQuery(any())).thenReturn(List.of(0.1, 0.2));
        when(qdrantClient.search(anyList(), eq(1L), anyList(), anyInt(), eq(0.35)))
                .thenReturn(List.of());
        when(chunkMapper.selectList(any())).thenReturn(List.of());
        when(rerankService.rerank(any(), anyList(), anyInt())).thenReturn(List.of());

        service.search(1L, List.of(9L), "ConcurrentHashMap demo", 100, 0.35, "HYBRID_RERANK");

        ArgumentCaptor<Integer> topKCaptor = ArgumentCaptor.forClass(Integer.class);
        verify(qdrantClient).search(anyList(), eq(1L), anyList(), topKCaptor.capture(), eq(0.35));
        int candidateK = topKCaptor.getValue();
        assertTrue(candidateK <= 15,
                "超大 topK 对应的向量候选条数必须钳制到 ≤15，实际候选条数=" + candidateK);
    }

    /**
     * KB-18：listDocuments 传入属于他人的 kbId，应先做归属校验并拒绝（403/404），
     * 而不是静默返回空列表让调用方误以为“该知识库无文档”。
     */
    @Test
    @DisplayName("KB-18: 查询他人 kbId 的文档列表必须先过归属校验")
    void listDocumentsForeignKbMustBeRejected() {
        KnowledgeBaseMapper kbMapper = mock(KnowledgeBaseMapper.class);
        DocumentMapper documentMapper = mock(DocumentMapper.class);
        ChunkMapper chunkMapper = mock(ChunkMapper.class);
        when(documentMapper.selectList(any())).thenReturn(List.of());

        KnowledgeBaseService service = newService(kbMapper, documentMapper, chunkMapper);

        assertThrows(BusinessException.class, () -> service.listDocuments(1L, 99L));
    }

    /**
     * KB-20：仅向量通道命中、余弦分为负（≤0）的切片，展示分必须按向量通道计算，
     * 不得因向量分 ≤0 而错误套用词法分支的 0.45 基础分。
     */
    @Test
    @DisplayName("KB-20: 负余弦分的向量命中不得回退词法展示分")
    void negativeVectorScoreHitMustNotFallbackToLexicalScore() {
        HybridSearchFusion fusion = new HybridSearchFusion();
        HybridSearchFusion.RankedItem vectorOnly = new HybridSearchFusion.RankedItem(
                "1:0", 1L, 1L, "a.md", 0, "vector-only hit", -0.2);

        List<HybridSearchFusion.FusedHit> hits = fusion.fuse(List.of(vectorOnly), List.of(), 5);

        assertEquals(1, hits.size());
        HybridSearchFusion.FusedHit hit = hits.get(0);
        assertEquals("vector", hit.getSource(), "命中通道必须保持向量通道");
        assertNotEquals(0.45, hit.getScore(), 1e-9,
                "负余弦分的向量命中不得套用词法分支基础分 0.45，实际展示分=" + hit.getScore());
    }
}
