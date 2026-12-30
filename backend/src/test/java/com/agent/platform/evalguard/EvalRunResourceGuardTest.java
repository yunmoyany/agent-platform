package com.agent.platform.evalguard;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.entity.AiEvalCase;
import com.agent.platform.entity.AiEvalDataset;
import com.agent.platform.entity.AiEvalRun;
import com.agent.platform.mapper.EvalCaseMapper;
import com.agent.platform.mapper.EvalDatasetMapper;
import com.agent.platform.mapper.EvalRunMapper;
import com.agent.platform.mapper.KnowledgeBaseMapper;
import com.agent.platform.service.HybridSearchFusion;
import com.agent.platform.service.KnowledgeBaseService;
import com.agent.platform.service.RagEvalService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 评测运行资源耗尽防护回归：
 * <ul>
 *   <li>单次评测用例数超过上限时直接 400，且不触发任何检索调用（避免 embedding / Qdrant / 关键词检索成本爆炸）；</li>
 *   <li>单评测集用例数达到上限后禁止继续追加；</li>
 *   <li>topK / threshold 越界值在服务层钳制后再下发检索与落库；</li>
 *   <li>全局并发槽位占满后新评测请求 429，不占用请求线程排队；</li>
 *   <li>检索抛异常时并发守卫与槽位必须释放，后续顺序重试可正常执行。</li>
 * </ul>
 */
class EvalRunResourceGuardTest {

    private final EvalDatasetMapper datasets = mock(EvalDatasetMapper.class);
    private final EvalCaseMapper cases = mock(EvalCaseMapper.class);
    private final EvalRunMapper runs = mock(EvalRunMapper.class);
    private final KnowledgeBaseMapper bases = mock(KnowledgeBaseMapper.class);
    private final KnowledgeBaseService kbService = mock(KnowledgeBaseService.class);
    private final RagEvalService service =
            new RagEvalService(datasets, cases, runs, bases, kbService, new ObjectMapper());

    private void ownedDataset(long dsId, long userId) {
        AiEvalDataset ds = new AiEvalDataset();
        ds.setId(dsId);
        ds.setUserId(userId);
        ds.setKbId(42L);
        when(datasets.selectById(dsId)).thenReturn(ds);
    }

    private AiEvalCase caseSpec(long id) {
        AiEvalCase c = new AiEvalCase();
        c.setId(id);
        c.setQuery("Q" + id);
        c.setExpectedKeyword("alpha");
        return c;
    }

    private List<AiEvalCase> manyCases(int n) {
        List<AiEvalCase> list = new ArrayList<>();
        for (int i = 1; i <= n; i++) list.add(caseSpec(i));
        return list;
    }

    @Test
    void runRejectsWhenCaseCountExceedsPerRunLimit() {
        ownedDataset(8L, 7L);
        when(cases.selectList(any())).thenReturn(manyCases(201));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.runEvaluation(7L, 8L, 5, 0.25));
        assertEquals(ErrorCode.BAD_REQUEST, ex.getErrorCode());
        // 超限用例不得触发任何检索调用，避免成本/资源耗尽。
        verify(kbService, never()).search(anyLong(), anyList(), anyString(), anyInt(), anyDouble(), anyString());
        verify(runs, never()).insert(any(AiEvalRun.class));
    }

    @Test
    void runAtCaseLimitIsAccepted() {
        ownedDataset(8L, 7L);
        when(cases.selectList(any())).thenReturn(manyCases(200));
        when(kbService.search(anyLong(), anyList(), anyString(), anyInt(), anyDouble(), anyString()))
                .thenReturn(List.of(new HybridSearchFusion.FusedHit(1L, 42L, "doc.md", 0, "alpha", 0.8, 0.01, "vector")));

        AiEvalRun run = assertDoesNotThrow(() -> service.runEvaluation(7L, 8L, 5, 0.25));
        assertEquals(200, run.getTotalCases());
    }

    @Test
    void addCaseRejectsWhenDatasetReachesCaseLimit() {
        ownedDataset(8L, 7L);
        when(cases.selectCount(any())).thenReturn(200L);

        RagEvalService.AddCaseReq req = new RagEvalService.AddCaseReq();
        req.setQuery("新增问题");
        req.setExpectedKeyword("新增关键词");

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.addCase(7L, 8L, req));
        assertEquals(ErrorCode.BAD_REQUEST, ex.getErrorCode());
        verify(cases, never()).insert(any(AiEvalCase.class));
    }

    @Test
    void topKAndThresholdAreClampedBeforeSearchAndPersisted() {
        ownedDataset(8L, 7L);
        when(cases.selectList(any())).thenReturn(List.of(caseSpec(1L)));
        AtomicReference<Double> vectorThreshold = new AtomicReference<>();
        AtomicReference<Double> keywordThreshold = new AtomicReference<>();
        when(kbService.search(anyLong(), anyList(), anyString(), anyInt(), anyDouble(), anyString()))
                .thenAnswer(inv -> {
                    String mode = inv.getArgument(5);
                    double t = inv.getArgument(4, Double.class);
                    if ("KEYWORD".equals(mode)) keywordThreshold.set(t);
                    else vectorThreshold.set(t);
                    return List.of(new HybridSearchFusion.FusedHit(1L, 42L, "doc.md", 0, "alpha", 0.8, 0.01, "vector"));
                });

        // 极端入参：topK=-3（应钳到 1），threshold=2.5（应钳到 1.0）。
        AiEvalRun run = service.runEvaluation(7L, 8L, -3, 2.5);
        assertEquals(1, run.getTopK());
        assertEquals(1.0, run.getThreshold(), 1e-9);
        assertEquals(1.0, vectorThreshold.get(), 1e-9);
        assertEquals(0.0, keywordThreshold.get(), 1e-9);
    }

    @Test
    void negativeThresholdIsClampedToFloor() {
        ownedDataset(8L, 7L);
        when(cases.selectList(any())).thenReturn(List.of(caseSpec(1L)));
        AtomicReference<Double> vectorThreshold = new AtomicReference<>();
        when(kbService.search(anyLong(), anyList(), anyString(), anyInt(), anyDouble(), anyString()))
                .thenAnswer(inv -> {
                    if (!"KEYWORD".equals(inv.getArgument(5))) {
                        vectorThreshold.set(inv.getArgument(4, Double.class));
                    }
                    return List.of();
                });

        AiEvalRun run = service.runEvaluation(7L, 8L, 5, -0.5);
        assertEquals(0.0, run.getThreshold(), 1e-9);
        assertEquals(0.0, vectorThreshold.get(), 1e-9);
    }

    @Test
    void globalConcurrencySlotFullRejectsWithTooManyRequests() throws Exception {
        ownedDataset(8L, 7L);
        ownedDataset(9L, 7L);
        ownedDataset(10L, 7L);
        when(cases.selectList(any())).thenReturn(List.of(caseSpec(1L)));

        CountDownLatch release = new CountDownLatch(1);
        when(kbService.search(anyLong(), anyList(), anyString(), anyInt(), anyDouble(), anyString()))
                .thenAnswer(inv -> {
                    release.await(5, TimeUnit.SECONDS);
                    return List.of(new HybridSearchFusion.FusedHit(1L, 42L, "doc.md", 0, "alpha", 0.8, 0.01, "vector"));
                });

        Thread first = new Thread(() -> service.runEvaluation(7L, 8L, 5, 0.25));
        Thread second = new Thread(() -> service.runEvaluation(7L, 9L, 5, 0.25));
        first.start();
        second.start();
        Thread.sleep(300); // 等待两个槽位被占用

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.runEvaluation(7L, 10L, 5, 0.25));
        assertEquals(ErrorCode.TOO_MANY_REQUESTS, ex.getErrorCode());

        release.countDown();
        first.join(5_000);
        second.join(5_000);
        assertFalse(first.isAlive());
        assertFalse(second.isAlive());
    }

    @Test
    void searchExceptionReleasesGuardAndSlotSoRetrySucceeds() {
        ownedDataset(8L, 7L);
        when(cases.selectList(any())).thenReturn(List.of(caseSpec(1L)));
        when(kbService.search(anyLong(), anyList(), anyString(), anyInt(), anyDouble(), anyString()))
                .thenThrow(new RuntimeException("embedding upstream unavailable"));

        // 上游检索异常原样向上抛出（服务层不包装），但 finally 必须释放守卫与并发槽位。
        assertThrows(RuntimeException.class, () -> service.runEvaluation(7L, 8L, 5, 0.25));
        // 上一次失败后守卫/槽位已释放，顺序重试不应再被 409 或 429 拦截。
        org.mockito.Mockito.doReturn(List.of(new HybridSearchFusion.FusedHit(1L, 42L, "doc.md", 0, "alpha", 0.8, 0.01, "vector")))
                .when(kbService).search(anyLong(), anyList(), anyString(), anyInt(), anyDouble(), anyString());
        assertDoesNotThrow(() -> service.runEvaluation(7L, 8L, 5, 0.25));
        verify(runs, org.mockito.Mockito.times(1)).insert(any(AiEvalRun.class));
    }
}
