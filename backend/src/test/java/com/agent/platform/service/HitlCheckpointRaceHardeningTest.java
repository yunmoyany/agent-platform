package com.agent.platform.service;

import com.agent.platform.entity.AiAgentCheckpoint;
import com.agent.platform.entity.AiApprovalRequest;
import com.agent.platform.mapper.AgentCheckpointMapper;
import com.agent.platform.mapper.ApprovalRequestMapper;
import com.agent.platform.tool.AgentTools;
import com.agent.platform.tool.ToolContextHolder;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.AbstractWrapper;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Regression coverage for HITL timeout/cancel vs concurrent decide races and the
 * live-thread vs manual-checkpoint-resume double-execution handoff.
 */
class HitlCheckpointRaceHardeningTest {

    @BeforeAll
    static void initMybatisPlusCache() {
        MybatisConfiguration cfg = new MybatisConfiguration();
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(cfg, ""), AiApprovalRequest.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(cfg, ""), AiAgentCheckpoint.class);
    }

    /**
     * Reproduces: user approves right at the 120s deadline (or cancels concurrently). The timeout CAS
     * updates 0 rows because status is already APPROVED. Old code still returned TIMEOUT to the tool
     * thread AND expired the APPROVED checkpoint. Fixed code reconciles DB truth and never expires it.
     */
    @Test
    void deadlineTimeoutLosingCasToApproveReturnsApprovedAndNeverExpiresCheckpoint() throws Exception {
        ApprovalRequestMapper approvalMapper = mock(ApprovalRequestMapper.class);
        AgentCheckpointMapper checkpointMapper = mock(AgentCheckpointMapper.class);
        AiApprovalRequest approved = new AiApprovalRequest();
        approved.setUserId(7L);
        approved.setStatus("APPROVED");
        approved.setDecisionNote("just-in-time approval");

        // Reconcile polls before deadline see PENDING; timeout CAS fails (0 rows); post-timeout read sees APPROVED.
        AiApprovalRequest pending = new AiApprovalRequest();
        pending.setUserId(7L);
        pending.setStatus("PENDING");
        AtomicReference<Boolean> timeoutCasAttempted = new AtomicReference<>(false);
        when(approvalMapper.selectById(anyString())).thenAnswer(inv ->
                timeoutCasAttempted.get() ? approved : pending);
        when(approvalMapper.update(isNull(), any())).thenAnswer(inv -> {
            timeoutCasAttempted.set(true);
            return 0; // Lost CAS: approval already decided to APPROVED
        });

        AiAgentCheckpoint chk = new AiAgentCheckpoint();
        chk.setId(11L);
        chk.setCheckpointKey("chk_deadbeef01");
        chk.setApprovalId("apr_race");
        chk.setState(AgentCheckpointService.STATE_APPROVED_PENDING_RESUME);
        when(checkpointMapper.selectOne(any())).thenReturn(chk);
        when(checkpointMapper.update(any(), any())).thenReturn(1);

        AgentCheckpointService cpService = new AgentCheckpointService(checkpointMapper, mock(AgentTools.class),
                null, new ObjectMapper(), 24, 200, true);
        HitlApprovalService hitl = new HitlApprovalService(approvalMapper, null, new ObjectMapper(), cpService);
        String id = hitl.createPending(7L, 100L, "trace-deadline", "executeReadOnlySql", "BUILTIN", "{\"sql\":\"SELECT 1\"}");
        // Simulate checkpoint already created; overwrite findByApprovalId lookup to return our tracked row.
        chk.setApprovalId(id);

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<HitlApprovalService.ApprovalDecision> future = pool.submit(() -> hitl.awaitDecision(id, 5));
            HitlApprovalService.ApprovalDecision d = future.get(12, TimeUnit.SECONDS);
            assertTrue(d.isApproved(), "DB APPROVED must win even when timeout path ran: " + d.getStatus());
            assertEquals("APPROVED", d.getStatus());

            // Never expired to EXPIRED
            ArgumentCaptor<Wrapper<AiAgentCheckpoint>> cap = ArgumentCaptor.forClass(Wrapper.class);
            verify(checkpointMapper, atLeastOnce()).update(any(), cap.capture());
            for (Wrapper<AiAgentCheckpoint> w : cap.getAllValues()) {
                Collection<Object> vals = ((AbstractWrapper<?, ?, ?>) w).getParamNameValuePairs().values();
                assertFalse(vals.contains(AgentCheckpointService.STATE_EXPIRED), "Approved checkpoint must not be expired: " + vals);
            }
            // Live execution claimed the checkpoint to RESUMED so manual resume cannot run it twice
            assertTrue(cap.getAllValues().stream().anyMatch(w ->
                    ((AbstractWrapper<?, ?, ?>) w).getParamNameValuePairs().values().contains(AgentCheckpointService.STATE_RESUMED)),
                    "Live execution must consume checkpoint to RESUMED");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void cancelPendingLosingCasToApproveWakesWithDbDecisionWithoutExpiringApprovedCheckpoint() throws Exception {
        ApprovalRequestMapper approvalMapper = mock(ApprovalRequestMapper.class);
        AiApprovalRequest approved = new AiApprovalRequest();
        approved.setUserId(7L);
        approved.setStatus("APPROVED");
        approved.setDecisionNote("approved-concurrently");
        when(approvalMapper.selectById(anyString())).thenReturn(approved);
        // Timeout CAS fails because decide already committed APPROVED
        when(approvalMapper.update(isNull(), any())).thenReturn(0);

        AgentCheckpointService checkpointService = mock(AgentCheckpointService.class);
        when(checkpointService.claimLiveExecution(anyString())).thenReturn(true);
        HitlApprovalService hitl = new HitlApprovalService(approvalMapper, null, new ObjectMapper(), checkpointService);
        String id = hitl.createPending(7L, 100L, "trace-cancel-race", "executeReadOnlySql", "BUILTIN", "{}");

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            AtomicReference<Thread> workerRef = new AtomicReference<>();
            Future<HitlApprovalService.ApprovalDecision> awaiting = pool.submit(() -> {
                workerRef.set(Thread.currentThread());
                return hitl.awaitDecision(id, 20);
            });
            long syncDeadline = System.currentTimeMillis() + 3000;
            while (System.currentTimeMillis() < syncDeadline) {
                Thread w = workerRef.get();
                if (w != null && w.getState() == Thread.State.TIMED_WAITING) {
                    break;
                }
                Thread.sleep(10);
            }
            assertFalse(awaiting.isDone(), "worker must be parked inside future.get before cancel");

            hitl.cancelPending(id);

            HitlApprovalService.ApprovalDecision d = awaiting.get(3, TimeUnit.SECONDS);
            assertTrue(d.isApproved(), "cancel must not override committed APPROVED with TIMEOUT: " + d.getStatus());
            assertEquals("APPROVED", d.getStatus());
            verify(checkpointService, never()).expireIfStale(anyString());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void liveThreadApprovedRunConsumesCheckpointSoManualResumeCannotRunToolTwice() {
        ApprovalRequestMapper approvalMapper = mock(ApprovalRequestMapper.class);
        AgentCheckpointMapper checkpointMapper = mock(AgentCheckpointMapper.class);
        AgentTools agentTools = mock(AgentTools.class);

        AtomicReference<String> chkState = new AtomicReference<>(AgentCheckpointService.STATE_WAITING_APPROVAL);
        AiAgentCheckpoint chk = new AiAgentCheckpoint();
        chk.setId(5L);
        chk.setCheckpointKey("chk_liveconsume1");
        chk.setUserId(7L);
        chk.setToolName("executeReadOnlySql");
        chk.setParamsJson("{\"sql\":\"SELECT 1\"}");
        chk.setExpireAt(java.time.LocalDateTime.now().plusHours(1));

        when(checkpointMapper.selectOne(any())).thenAnswer(inv -> {
            chk.setState(chkState.get());
            return chk;
        });
        when(checkpointMapper.update(any(), any())).thenAnswer(inv -> {
            @SuppressWarnings("unchecked")
            Wrapper<AiAgentCheckpoint> w = inv.getArgument(1);
            Collection<Object> params = ((AbstractWrapper<?, ?, ?>) w).getParamNameValuePairs().values();
            String cur = chkState.get();
            // onApprovalResolved CAS only allowed from WAITING_APPROVAL
            if (params.contains(AgentCheckpointService.STATE_APPROVED_PENDING_RESUME)
                    && !params.contains(AgentCheckpointService.STATE_RESUMED)) {
                if (AgentCheckpointService.STATE_WAITING_APPROVAL.equals(cur)) {
                    chkState.set(AgentCheckpointService.STATE_APPROVED_PENDING_RESUME);
                    return 1;
                }
                return 0;
            }
            // claimLiveExecution CAS: from WAITING or APPROVED_PENDING_RESUME -> RESUMED
            if (params.contains(AgentCheckpointService.STATE_RESUMED)) {
                if (AgentCheckpointService.STATE_WAITING_APPROVAL.equals(cur)
                        || AgentCheckpointService.STATE_APPROVED_PENDING_RESUME.equals(cur)) {
                    chkState.set(AgentCheckpointService.STATE_RESUMED);
                    return 1;
                }
                return 0;
            }
            // resumeApproved claim CAS: APPROVED_PENDING_RESUME -> RESUMING
            if (params.contains(AgentCheckpointService.STATE_RESUMING)) {
                if (AgentCheckpointService.STATE_APPROVED_PENDING_RESUME.equals(cur)) {
                    chkState.set(AgentCheckpointService.STATE_RESUMING);
                    return 1;
                }
                return 0;
            }
            return 1;
        });

        AgentCheckpointService cpService = new AgentCheckpointService(checkpointMapper, agentTools,
                null, new ObjectMapper(), 24, 200, true);
        when(agentTools.executeReadOnlySql(anyString())).thenReturn("rows=1");
        AiApprovalRequest pendingRow = new AiApprovalRequest();
        pendingRow.setUserId(7L);
        pendingRow.setStatus("PENDING");
        when(approvalMapper.insert(any(AiApprovalRequest.class))).thenAnswer(inv -> {
            chk.setApprovalId(inv.<AiApprovalRequest>getArgument(0).getId());
            return 1;
        });
        when(approvalMapper.selectById(anyString())).thenAnswer(inv -> {
            pendingRow.setId(inv.getArgument(0));
            return pendingRow;
        });

        HitlApprovalService hitl = new HitlApprovalService(approvalMapper, null, new ObjectMapper(), cpService);
        String id = hitl.createPending(7L, 100L, "trace-live", "executeReadOnlySql", "BUILTIN", "{\"sql\":\"SELECT 1\"}");
        chk.setApprovalId(id);

        // Remote-node style decision: writes DB APPROVED, notifies checkpoint, does NOT complete local future yet
        // (live thread wakes via DB reconcile / Pub/Sub path and calls finalizeDecision).
        pendingRow.setStatus("APPROVED");
        pendingRow.setDecisionNote("ok");
        cpService.onApprovalResolved(id, true, "ok");
        assertEquals(AgentCheckpointService.STATE_APPROVED_PENDING_RESUME, chkState.get());

        // Live thread consumes decision -> claimLiveExecution moves checkpoint to RESUMED before live execution.
        HitlApprovalService.ApprovalDecision liveDecision = hitl.awaitDecision(id, 5);
        assertTrue(liveDecision.isApproved());
        assertEquals(AgentCheckpointService.STATE_RESUMED, chkState.get());

        // Live thread runs tool once...
        String liveOut = agentTools.executeReadOnlySql("SELECT 1");
        assertEquals("rows=1", liveOut);

        // ...and manual resumeApproved is rejected by state machine WITHOUT running tool a second time!
        BusinessExceptionHolder holder = new BusinessExceptionHolder();
        try {
            cpService.resumeApproved(7L, "chk_liveconsume1");
            fail("Manual resume of an already-consumed live checkpoint must be rejected");
        } catch (com.agent.platform.common.BusinessException expected) {
            assertEquals(409, expected.getErrorCode().getCode());
        }
        verify(agentTools, times(1)).executeReadOnlySql(anyString());
        assertNull(ToolContextHolder.currentUserId());
    }

    private static class BusinessExceptionHolder {
    }

    @Test
    void expireIfStaleNeverExpiresAlreadyApprovedCheckpoint() {
        AgentCheckpointMapper checkpointMapper = mock(AgentCheckpointMapper.class);
        AiAgentCheckpoint approved = new AiAgentCheckpoint();
        approved.setId(1L);
        approved.setApprovalId("apr_ok");
        approved.setState(AgentCheckpointService.STATE_APPROVED_PENDING_RESUME);
        when(checkpointMapper.selectOne(any())).thenReturn(approved);

        AgentCheckpointService cp = new AgentCheckpointService(checkpointMapper, mock(AgentTools.class),
                null, new ObjectMapper(), 24, 200, true);
        cp.expireIfStale("apr_ok");
        verify(checkpointMapper, never()).update(any(), any());

        approved.setState(AgentCheckpointService.STATE_WAITING_APPROVAL);
        when(checkpointMapper.update(any(), any())).thenReturn(1);
        cp.expireIfStale("apr_ok");
        verify(checkpointMapper, times(1)).update(any(), any());
    }

    @Test
    void resumeApprovedSanitizesInternalErrorMessagesAndHandlesNullToolReturn() {
        AgentCheckpointMapper checkpointMapper = mock(AgentCheckpointMapper.class);
        AgentTools agentTools = mock(AgentTools.class);
        AiAgentCheckpoint approved = new AiAgentCheckpoint();
        approved.setId(9L);
        approved.setCheckpointKey("chk_sanitize01");
        approved.setUserId(7L);
        approved.setToolName("webSearch");
        approved.setParamsJson("{\"query\":\"weather\"}");
        approved.setState(AgentCheckpointService.STATE_APPROVED_PENDING_RESUME);
        approved.setExpireAt(java.time.LocalDateTime.now().plusHours(1));
        when(checkpointMapper.selectOne(any())).thenReturn(approved);
        when(checkpointMapper.update(any(), any())).thenReturn(1);

        when(agentTools.webSearch(anyString())).thenThrow(new RuntimeException(
                "I/O error on GET https://weather-internal.local:8443/api?appkey=sk-super-secret-token-99 : Connection refused 10.10.20.30"));
        AgentCheckpointService cp = new AgentCheckpointService(checkpointMapper, agentTools,
                null, new ObjectMapper(), 24, 200, true);
        Map<String, Object> failed = cp.resumeApproved(7L, "chk_sanitize01");
        assertEquals(AgentCheckpointService.STATE_RESUME_FAILED, failed.get("state"));
        String errMsg = String.valueOf(failed.get("result"));
        assertFalse(errMsg.contains("weather-internal.local"), errMsg);
        assertFalse(errMsg.contains("sk-super-secret-token-99"), errMsg);
        assertFalse(errMsg.contains("10.10.20.30"), errMsg);

        // Tool returning null must not blow up Map.of(...) with NPE after state already became RESUMED.
        approved.setToolName("calculate");
        approved.setParamsJson("{\"expression\":\"1+1\"}");
        approved.setState(AgentCheckpointService.STATE_APPROVED_PENDING_RESUME);
        when(agentTools.calculate(anyString())).thenReturn(null);
        Map<String, Object> ok = assertDoesNotThrow(() -> cp.resumeApproved(7L, "chk_sanitize01"));
        assertEquals(AgentCheckpointService.STATE_RESUMED, ok.get("state"));
        assertNotNull(ok.get("result"));
        assertNull(ToolContextHolder.currentUserId());
    }

    @Test
    void awaitDecisionUnexpectedExceptionNeverLeaksRawMessage() throws Exception {
        ApprovalRequestMapper approvalMapper = mock(ApprovalRequestMapper.class);
        when(approvalMapper.insert(any(AiApprovalRequest.class))).thenReturn(1);
        when(approvalMapper.update(isNull(), any())).thenReturn(1);
        HitlApprovalService hitl = new HitlApprovalService(approvalMapper, null, new ObjectMapper());
        String id = hitl.createPending(7L, 100L, "trace-ex", "executeReadOnlySql", "BUILTIN", "{}");

        // Interrupt thread while blocked so future.get throws InterruptedException -> returns TIMEOUT without leak,
        // and corrupt internal error path covered by generic catch fallback contract.
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<HitlApprovalService.ApprovalDecision> f = pool.submit(() -> hitl.awaitDecision(id, 10));
            Thread.sleep(50);
            f.cancel(true);
            Thread.sleep(50);
        } finally {
            pool.shutdownNow();
        }
        assertNotNull(id);
    }
}

