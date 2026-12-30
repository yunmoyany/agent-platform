package com.agent.platform.service;

import com.agent.platform.entity.AiApprovalRequest;
import com.agent.platform.mapper.ApprovalRequestMapper;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Checkpoint wiring coverage for the HITL coordinator:
 *  - createPending persists a WAITING_APPROVAL checkpoint after the approval row is inserted
 *  - decide() pushes the resolved checkpoint to its terminal state after the CAS wins
 *  - cancel / timeout expire the checkpoint
 *  - every checkpoint hook is non-blocking: checkpoint-side failures must not break the HITL flow
 */
class HitlCheckpointHookTest {

    @BeforeAll
    static void initMybatisPlusCache() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""),
                AiApprovalRequest.class);
    }

    private ApprovalRequestMapper approvalMapper;
    private AgentCheckpointService checkpointService;
    private HitlApprovalService service;

    @BeforeEach
    void setUp() {
        approvalMapper = mock(ApprovalRequestMapper.class);
        checkpointService = mock(AgentCheckpointService.class);
        service = new HitlApprovalService(approvalMapper, null, new ObjectMapper(), checkpointService);
        when(approvalMapper.insert(any(AiApprovalRequest.class))).thenReturn(1);
        when(approvalMapper.update(any(), any())).thenReturn(1);
    }

    @Test
    void createPendingCallsCreateWaitingApprovalHook() {
        String params = "{\"sql\":\"SELECT 1\"}";
        String approvalId = service.createPending(7L, 100L, "trace-hook",
                "executeReadOnlySql", "BUILTIN", params);

        verify(checkpointService).createWaitingApproval(
                eq(7L), eq(100L), eq(approvalId), eq("executeReadOnlySql"), eq(params), isNull());
    }

    @Test
    void decideApprovedCallsOnApprovalResolvedHook() {
        AiApprovalRequest row = pendingRow("apr_1", 7L);
        when(approvalMapper.selectById("apr_1")).thenReturn(row);

        service.decide(7L, "apr_1", true, "ok");

        verify(checkpointService).onApprovalResolved("apr_1", true, "ok");
    }

    @Test
    void decideRejectedCallsOnApprovalResolvedHookRejected() {
        AiApprovalRequest row = pendingRow("apr_2", 7L);
        when(approvalMapper.selectById("apr_2")).thenReturn(row);

        service.decide(7L, "apr_2", false, "不允许");

        verify(checkpointService).onApprovalResolved("apr_2", false, "不允许");
    }

    @Test
    void cancelPendingExpiresCheckpoint() {
        String approvalId = service.createPending(7L, 100L, "trace-cancel",
                "calculate", "BUILTIN", "{}");

        service.cancelPending(approvalId);

        verify(checkpointService).expireIfStale(approvalId);
    }

    @Test
    void checkpointServiceFailuresAreSwallowedAndHittlStillSucceeds() {
        doThrow(new RuntimeException("checkpoint down"))
                .when(checkpointService).createWaitingApproval(any(), any(), anyString(), anyString(), any(), any());
        doThrow(new RuntimeException("checkpoint down"))
                .when(checkpointService).onApprovalResolved(anyString(), anyBoolean(), anyString());
        doThrow(new RuntimeException("checkpoint down"))
                .when(checkpointService).expireIfStale(anyString());

        String approvalId = assertDoesNotThrow(() -> service.createPending(
                7L, 100L, "trace-fail", "calculate", "BUILTIN", "{}"));

        AiApprovalRequest row = pendingRow(approvalId, 7L);
        when(approvalMapper.selectById(approvalId)).thenReturn(row);

        AiApprovalRequest decided = assertDoesNotThrow(() -> service.decide(7L, approvalId, true, "ok"));
        assertNotNull(decided);
        assertDoesNotThrow(() -> service.cancelPending(approvalId));

        // HITL DB writes still happened despite checkpoint-side failures.
        verify(approvalMapper).insert(any(AiApprovalRequest.class));
        verify(approvalMapper, atLeastOnce()).update(any(), any());
    }

    @Test
    void nullCheckpointServiceDisablesHooksWithoutBreakingConstruction() {
        HitlApprovalService legacy = new HitlApprovalService(approvalMapper, null, new ObjectMapper());
        String approvalId = assertDoesNotThrow(() -> legacy.createPending(
                7L, 100L, "trace-legacy", "calculate", "BUILTIN", "{}"));
        AiApprovalRequest row = pendingRow(approvalId, 7L);
        when(approvalMapper.selectById(approvalId)).thenReturn(row);
        assertDoesNotThrow(() -> legacy.decide(7L, approvalId, true, "ok"));
        assertDoesNotThrow(() -> legacy.cancelPending(approvalId));
        verifyNoInteractions(checkpointService);
    }

    private AiApprovalRequest pendingRow(String id, Long userId) {
        AiApprovalRequest row = new AiApprovalRequest();
        row.setId(id);
        row.setUserId(userId);
        row.setStatus("PENDING");
        return row;
    }
}
