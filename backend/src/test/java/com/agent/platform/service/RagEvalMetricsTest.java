package com.agent.platform.service;

import com.agent.platform.common.BusinessException;
import com.agent.platform.entity.AiEvalCase;
import com.agent.platform.entity.AiEvalDataset;
import com.agent.platform.entity.AiKnowledgeBase;
import com.agent.platform.mapper.EvalCaseMapper;
import com.agent.platform.mapper.EvalDatasetMapper;
import com.agent.platform.mapper.EvalRunMapper;
import com.agent.platform.mapper.KnowledgeBaseMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RagEvalMetricsTest {
    private final EvalDatasetMapper datasets = mock(EvalDatasetMapper.class);
    private final EvalCaseMapper cases = mock(EvalCaseMapper.class);
    private final KnowledgeBaseMapper bases = mock(KnowledgeBaseMapper.class);
    private final KnowledgeBaseService search = mock(KnowledgeBaseService.class);
    private final ObjectMapper json = new ObjectMapper();
    private final RagEvalService service = new RagEvalService(datasets, cases, mock(EvalRunMapper.class), bases, search, json);

    @Test
    void benchmarkAnswersSurviveChunkingWithoutIncludingQueries() {
        var kb = new AiKnowledgeBase();
        kb.setUserId(7L);
        when(bases.selectById(42L)).thenReturn(kb);
        var saved = new ArrayList<AiEvalCase>();
        when(datasets.insert(any(AiEvalDataset.class))).thenAnswer(call -> {
            call.getArgument(0, AiEvalDataset.class).setId(8L);
            return 1;
        });
        when(cases.insert(any(AiEvalCase.class))).thenAnswer(call -> {
            saved.add(call.getArgument(0));
            return 1;
        });
        service.seedJavaBenchmark(7L, 42L);
        assertEquals(24, saved.size());
        assertEquals(24, saved.stream().map(AiEvalCase::getQuery).distinct().count());
        assertEquals(24, saved.stream().map(AiEvalCase::getExpectedKeyword).distinct().count());
        var answers = saved.stream().map(c -> json.valueToTree(c).path("referenceAnswer").asText()).toList();
        var chunks = new TextChunker().chunk(String.join("\n\n", answers), 150, 0);
        assertEquals(24, chunks.size(), "每题应独立成块，避免 Top-5 覆盖整个语料库");
        for (int i = 0; i < saved.size(); i++) {
            var c = saved.get(i);
            assertEquals(8L, c.getDatasetId());
            assertFalse(chunks.get(i).contains(c.getQuery()));
            assertTrue(chunks.get(i).contains(c.getExpectedKeyword()), c.getQuery());
            assertEquals(1, chunks.stream().filter(s -> s.contains(c.getExpectedKeyword())).count(), c.getQuery());
        }
    }

    @Test
    void blankExpectationMustNotCountAsAHit() {
        var hits = List.of(hit("any content"));
        assertEquals(0, RagEvalService.findFirstMatchRank(hits, "  ", null));
        assertEquals(1, RagEvalService.findFirstMatchRank(hits, null, "DOC.md"));
    }

    @Test
    void blankKeywordIsRejectedBeforeSaving() {
        ownedDataset();
        var req = new RagEvalService.AddCaseReq();
        req.setQuery("为什么？");
        req.setExpectedKeyword("  ");
        assertThrows(BusinessException.class, () -> service.addCase(7L, 8L, req));
    }

    @Test
    void alternatesColdStartAndPreservesStrategyScores() throws Exception {
        ownedDataset();
        var a = new AiEvalCase();
        a.setQuery("A");
        a.setExpectedKeyword("alpha");
        var b = new AiEvalCase();
        b.setQuery("B");
        b.setExpectedKeyword("beta");
        when(cases.selectList(any())).thenReturn(List.of(a, b));
        var order = new ArrayList<String>();
        when(search.search(eq(7L), eq(List.of(42L)), anyString(), eq(5), anyDouble(), anyString())).thenAnswer(call -> {
            String mode = call.getArgument(5);
            String query = call.getArgument(2);
            assertEquals(mode.equals("KEYWORD") ? 0.0 : 0.25, call.getArgument(4, Double.class));
            if (!mode.equals("KEYWORD")) order.add(query + mode);
            return switch (mode) {
                case "VECTOR" -> List.of(hit("other"), hit("alpha"));
                case "KEYWORD" -> List.of(hit("beta"));
                case "HYBRID" -> List.of(hit("alpha"), hit("beta"));
                default -> throw new AssertionError(mode);
            };
        });
        var run = service.runEvaluation(7L, 8L, 5, 0.25);
        assertEquals(List.of("AVECTOR", "AHYBRID", "BHYBRID", "BVECTOR"), order);
        assertEquals(50.0, run.getVectorRecall());
        assertEquals(0.25, run.getVectorMrr());
        assertEquals(50.0, run.getKeywordRecall());
        assertEquals(0.5, run.getKeywordMrr());
        assertEquals(100.0, run.getHybridRecall());
        assertEquals(0.75, run.getHybridMrr());
        assertEquals(2, json.readTree(run.getDetailsJson()).get(1).get("hybridRank").asInt());
    }

    private void ownedDataset() {
        var ds = new AiEvalDataset();
        ds.setId(8L);
        ds.setUserId(7L);
        ds.setKbId(42L);
        when(datasets.selectById(8L)).thenReturn(ds);
    }

    private HybridSearchFusion.FusedHit hit(String text) {
        return new HybridSearchFusion.FusedHit(1L, 42L, "doc.md", 0, text, 0.8, 0.02, "vector");
    }

    @Test
    void shouldComputeFirstMatchRankAccurately() {
        var hits = List.of(
                new HybridSearchFusion.FusedHit(1L, 1L, "docA.md", 0, "ArrayList 默认容量 10", 0.88, 0.02, "vector"),
                new HybridSearchFusion.FusedHit(1L, 1L, "docA.md", 1, "ConcurrentHashMap 使用 CAS 加 synchronized", 0.81, 0.018, "vector+keyword")
        );
        assertEquals(1, RagEvalService.findFirstMatchRank(hits, "默认容量", null));
        assertEquals(2, RagEvalService.findFirstMatchRank(hits, "CAS", "docA"));
        assertEquals(0, RagEvalService.findFirstMatchRank(hits, "不存在的关键词", null));
    }
}
