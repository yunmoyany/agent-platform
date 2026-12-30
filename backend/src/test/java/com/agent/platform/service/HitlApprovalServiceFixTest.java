package com.agent.platform.service;

import com.agent.platform.entity.AiApprovalRequest;
import com.agent.platform.mapper.ApprovalRequestMapper;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Fix coverage for P1-2 (DB reconcile after lost Pub/Sub), P3-11 (DB state wins at the boundary)
 * and P1-1 (cancelPending wakes the suspended future and removes the holder).
 */
class HitlApprovalServiceFixTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @BeforeAll
    static void initMybatisPlusCache() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiApprovalRequest.class);
    }

    @Test
    void reconcileWakesFromDbWhenPubSubMessageIsLost() throws Exception {
        ApprovalRequestMapper mapper = mock(ApprovalRequestMapper.class);
        AiApprovalRequest approvedRow = new AiApprovalRequest();
        approvedRow.setUserId(7L);
        approvedRow.setStatus("APPROVED");
        approvedRow.setDecisionNote("approved-via-db");
        when(mapper.insert(any(AiApprovalRequest.class))).thenAnswer(inv -> {
            approvedRow.setId(inv.<AiApprovalRequest>getArgument(0).getId());
            return 1;
        });
        // DB already shows a decided state, but no local future signal and no Pub/Sub arrives.
        when(mapper.selectById(anyString())).thenReturn(approvedRow);
        when(mapper.update(isNull(), any())).thenReturn(1);

        HitlApprovalService hitl = new HitlApprovalService(mapper, null, MAPPER);
        String approvalId = hitl.createPending(7L, 100L, "trace-recon", "executeReadOnlySql", "BUILTIN", "{}");

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<HitlApprovalService.ApprovalDecision> future =
                    pool.submit(() -> hitl.awaitDecision(approvalId, 30));
            HitlApprovalService.ApprovalDecision decision = future.get(8, TimeUnit.SECONDS);
            assertTrue(decision.isApproved());
            assertEquals("APPROVED", decision.getStatus());
            assertEquals("approved-via-db", decision.getNote());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void cancelPendingWakesSuspendedFutureAndRemovesHolder() throws Exception {
        ApprovalRequestMapper mapper = mock(ApprovalRequestMapper.class);
        when(mapper.insert(any(AiApprovalRequest.class))).thenReturn(1);
        when(mapper.update(isNull(), any())).thenReturn(1);

        HitlApprovalService hitl = new HitlApprovalService(mapper, null, MAPPER);
        String approvalId = hitl.createPending(7L, 100L, "trace-cancel", "executeReadOnlySql", "BUILTIN", "{}");

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<HitlApprovalService.ApprovalDecision> future =
                    pool.submit(() -> hitl.awaitDecision(approvalId, 30));
            Thread.sleep(100);
            assertFalse(future.isDone(), "must stay suspended before cancel");

            hitl.cancelPending(approvalId);

            HitlApprovalService.ApprovalDecision decision = future.get(3, TimeUnit.SECONDS);
            assertFalse(decision.isApproved());
            assertEquals("TIMEOUT", decision.getStatus());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void awaitDecisionTreatsMissingHolderAsInvalidSession() {
        ApprovalRequestMapper mapper = mock(ApprovalRequestMapper.class);
        HitlApprovalService hitl = new HitlApprovalService(mapper, null, MAPPER);

        HitlApprovalService.ApprovalDecision decision = hitl.awaitDecision("apr_unknown", 10);
        assertFalse(decision.isApproved());
        assertEquals("TIMEOUT", decision.getStatus());
    }
}
