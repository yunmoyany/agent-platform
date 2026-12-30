package com.agent.platform.service;

import com.agent.platform.common.BusinessException;
import com.agent.platform.entity.AiEvalCase;
import com.agent.platform.entity.AiEvalDataset;
import com.agent.platform.entity.AiEvalRun;
import com.agent.platform.mapper.EvalCaseMapper;
import com.agent.platform.mapper.EvalDatasetMapper;
import com.agent.platform.mapper.EvalRunMapper;
import com.agent.platform.mapper.KnowledgeBaseMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * KB-07: concurrent evaluation runs for the same user/dataset are rejected with 409,
 * and the in-flight guard is released after completion.
 */
class RagEvalConcurrencyFixTest {

    private final EvalDatasetMapper datasets = mock(EvalDatasetMapper.class);
    private final EvalCaseMapper cases = mock(EvalCaseMapper.class);
    private final EvalRunMapper runs = mock(EvalRunMapper.class);
    private final KnowledgeBaseMapper bases = mock(KnowledgeBaseMapper.class);
    private final KnowledgeBaseService kbService = mock(KnowledgeBaseService.class);
    private final RagEvalService service = new RagEvalService(datasets, cases, runs, bases, kbService, new ObjectMapper());

    private void ownedDataset() {
        AiEvalDataset ds = new AiEvalDataset();
        ds.setId(8L);
        ds.setUserId(7L);
        ds.setKbId(42L);
        when(datasets.selectById(8L)).thenReturn(ds);
    }

    @Test
    void concurrentRunOnSameDatasetIsRejectedWithConflict() throws Exception {
        ownedDataset();
        AiEvalCase c = new AiEvalCase();
        c.setId(1L);
        c.setQuery("Q");
        c.setExpectedKeyword("alpha");
        when(cases.selectList(any())).thenReturn(List.of(c));

        CountDownLatch release = new CountDownLatch(1);
        when(kbService.search(anyLong(), anyList(), anyString(), anyInt(), anyDouble(), anyString())).thenAnswer(inv -> {
            release.await(5, TimeUnit.SECONDS);
            return List.of(new HybridSearchFusion.FusedHit(1L, 42L, "doc.md", 0, "alpha", 0.8, 0.01, "vector"));
        });

        Thread first = new Thread(() -> service.runEvaluation(7L, 8L, 5, 0.25));
        first.start();
        // Wait until the first run has acquired the guard.
        Thread.sleep(200);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.runEvaluation(7L, 8L, 5, 0.25));
        assertEquals("CONFLICT", ex.getErrorCode().name());

        release.countDown();
        first.join(5_000);
        assertFalse(first.isAlive());
    }

    @Test
    void guardIsReleasedAfterCompletion() {
        ownedDataset();
        AiEvalCase c = new AiEvalCase();
        c.setId(1L);
        c.setQuery("Q");
        c.setExpectedKeyword("alpha");
        when(cases.selectList(any())).thenReturn(List.of(c));
        when(kbService.search(anyLong(), anyList(), anyString(), anyInt(), anyDouble(), anyString()))
                .thenReturn(List.of(new HybridSearchFusion.FusedHit(1L, 42L, "doc.md", 0, "alpha", 0.8, 0.01, "vector")));

        service.runEvaluation(7L, 8L, 5, 0.25);
        // Second sequential run must not be blocked: guard released after the first finished.
        assertDoesNotThrow(() -> service.runEvaluation(7L, 8L, 5, 0.25));
        verify(runs, times(2)).insert(any(AiEvalRun.class));
    }
}
