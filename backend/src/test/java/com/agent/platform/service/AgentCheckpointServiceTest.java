package com.agent.platform.service;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.entity.AiAgentCheckpoint;
import com.agent.platform.mapper.AgentCheckpointMapper;
import com.agent.platform.tool.AgentTools;
import com.agent.platform.tool.ToolContextHolder;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class AgentCheckpointServiceTest {

    private static final Long USER_1 = 1001L;
    private static final Long USER_2 = 1002L;

    @BeforeAll
    static void initMybatisPlusLambdaCache() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""),
                AiAgentCheckpoint.class);
    }

    private AgentCheckpointMapper mapper;
    private AgentTools agentTools;
    private HistoryService historyService;
    private AgentCheckpointService service;

    @BeforeEach
    void setUp() {
        mapper = mock(AgentCheckpointMapper.class);
        agentTools = mock(AgentTools.class);
        historyService = mock(HistoryService.class);
        service = new AgentCheckpointService(mapper, agentTools, historyService, new ObjectMapper(),
                24L, 200, true);
        ToolContextHolder.clear();
    }

    @AfterEach
    void tearDown() {
        ToolContextHolder.clear();
    }

    private AiAgentCheckpoint row(Long id, Long userId, String approvalId, String toolName,
                                  String state, String paramsJson, LocalDateTime expireAt) {
        AiAgentCheckpoint r = new AiAgentCheckpoint();
        r.setId(id);
        r.setUserId(userId);
        r.setSessionId(77L);
        r.setApprovalId(approvalId);
        r.setToolName(toolName);
        r.setParamsJson(paramsJson);
        r.setState(state);
        r.setCheckpointKey("chk_" + id);
        r.setExpireAt(expireAt == null ? LocalDateTime.now().plusHours(1) : expireAt);
        return r;
    }

    @Test
    void happyPathWaitingApprovalToResumedExecutesReadOnlyToolOnce() {
        // 1. create waiting approval
        when(mapper.selectOne(any())).thenReturn(null);
        AiAgentCheckpoint[] created = new AiAgentCheckpoint[1];
        when(mapper.insert(any(AiAgentCheckpoint.class))).thenAnswer(inv -> {
            created[0] = inv.getArgument(0);
            created[0].setId(1L);
            return 1;
        });

        AiAgentCheckpoint pending = service.createWaitingApproval(USER_1, 77L, "apr_1",
                "executeReadOnlySql", "{\"sql\":\"SELECT 1\"}", null);
        assertNotNull(pending);
        assertEquals(AgentCheckpointService.STATE_WAITING_APPROVAL, pending.getState());
        assertTrue(pending.getCheckpointKey().startsWith("chk_"));

        // 2. approval resolved -> APPROVED_PENDING_RESUME
        AiAgentCheckpoint approved = row(1L, USER_1, "apr_1", "executeReadOnlySql",
                AgentCheckpointService.STATE_APPROVED_PENDING_RESUME, "{\"sql\":\"SELECT 1\"}", null);
        when(mapper.selectOne(any())).thenReturn(approved);
        when(mapper.update(any(), any())).thenReturn(1);

        AiAgentCheckpoint resolved = service.onApprovalResolved("apr_1", true, "ok");
        assertEquals(AgentCheckpointService.STATE_APPROVED_PENDING_RESUME, resolved.getState());

        // 3. resume approved checkpoint
        when(agentTools.executeReadOnlySql(anyString())).thenReturn("SQL 执行成功（1 行）");
        Map<String, Object> result = service.resumeApproved(USER_1, "chk_1");

        assertEquals(AgentCheckpointService.STATE_RESUMED, result.get("state"));
        assertEquals("SQL 执行成功（1 行）", result.get("result"));
        verify(agentTools, times(1)).executeReadOnlySql("SELECT 1");
        verify(historyService, times(1)).appendAssistantMessage(eq(USER_1), eq(77L), anyString(),
                eq(null), eq(null), eq(0), eq(0), eq(0L));
    }

    @Test
    void rejectedPathDoesNotResumeAndNeverCallsTool() {
        AiAgentCheckpoint rejected = row(2L, USER_1, "apr_2", "executeReadOnlySql",
                AgentCheckpointService.STATE_REJECTED, "{\"sql\":\"SELECT 1\"}", null);
        when(mapper.selectOne(any())).thenReturn(rejected);
        when(mapper.update(any(), any())).thenReturn(1);

        AiAgentCheckpoint resolved = service.onApprovalResolved("apr_2", false, "不允许");
        assertEquals(AgentCheckpointService.STATE_REJECTED, resolved.getState());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.resumeApproved(USER_1, "chk_2"));
        assertEquals(ErrorCode.CONFLICT, ex.getErrorCode());
        verifyNoInteractions(agentTools);
    }

    @Test
    void expiredCheckpointResumeRejectedWithConflict() {
        AiAgentCheckpoint expired = row(3L, USER_1, "apr_3", "executeReadOnlySql",
                AgentCheckpointService.STATE_APPROVED_PENDING_RESUME, "{\"sql\":\"SELECT 1\"}",
                LocalDateTime.now().minusMinutes(1));
        when(mapper.selectOne(any())).thenReturn(expired);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.resumeApproved(USER_1, "chk_3"));
        assertEquals(ErrorCode.CONFLICT, ex.getErrorCode());
        verifyNoInteractions(agentTools);
    }

    @Test
    void onApprovalResolvedIsIdempotentOnRepeatedBroadcast() {
        AiAgentCheckpoint alreadyApproved = row(4L, USER_1, "apr_4", "executeReadOnlySql",
                AgentCheckpointService.STATE_APPROVED_PENDING_RESUME, "{}", null);
        when(mapper.selectOne(any())).thenReturn(alreadyApproved);

        service.onApprovalResolved("apr_4", true, "first");
        service.onApprovalResolved("apr_4", true, "replay");

        // Already in target state: no CAS update issued on either replay.
        verify(mapper, never()).update(any(), any());
    }

    @Test
    void duplicateResumeClaimIsRejectedAndToolRunsOnlyOnce() {
        AiAgentCheckpoint approved = row(5L, USER_1, "apr_5", "executeReadOnlySql",
                AgentCheckpointService.STATE_APPROVED_PENDING_RESUME, "{\"sql\":\"SELECT 1\"}", null);
        when(mapper.selectOne(any())).thenReturn(approved);
        // claim CAS = 1, RESUMED CAS = 1, second-node claim CAS = 0
        AtomicInteger updateSeq = new AtomicInteger(0);
        when(mapper.update(any(), any())).thenAnswer(inv -> updateSeq.incrementAndGet() <= 2 ? 1 : 0);
        when(agentTools.executeReadOnlySql(anyString())).thenReturn("ok");

        Map<String, Object> first = service.resumeApproved(USER_1, "chk_5");
        assertEquals(AgentCheckpointService.STATE_RESUMED, first.get("state"));

        // Second concurrent resume: claim CAS misses (0 rows) -> CONFLICT, no second tool call.
        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.resumeApproved(USER_1, "chk_5"));
        assertEquals(ErrorCode.CONFLICT, ex.getErrorCode());
        verify(agentTools, times(1)).executeReadOnlySql(anyString());
    }

    @Test
    void otherUserCheckpointIsNotFoundAndToolIsNotCalled() {
        when(mapper.selectOne(any())).thenReturn(null);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.resumeApproved(USER_2, "chk_99"));
        assertEquals(ErrorCode.NOT_FOUND, ex.getErrorCode());
        verifyNoInteractions(agentTools);
    }

    @Test
    void toolContextBoundToTenantDuringExecutionAndClearedAfterwards() {
        AiAgentCheckpoint approved = row(6L, USER_1, "apr_6", "executeReadOnlySql",
                AgentCheckpointService.STATE_APPROVED_PENDING_RESUME, "{\"sql\":\"SELECT 1\"}", null);
        when(mapper.selectOne(any())).thenReturn(approved);
        when(mapper.update(any(), any())).thenReturn(1);
        when(agentTools.executeReadOnlySql(anyString())).thenAnswer(inv -> {
            assertEquals(USER_1, ToolContextHolder.currentUserId(), "tenant bound during tool call");
            return "rows";
        });

        service.resumeApproved(USER_1, "chk_6");

        assertNull(ToolContextHolder.currentUserId(), "ThreadLocal cleared in finally");
    }

    @Test
    void toolFailurePersistsResumeFailedAndTruncatesError() {
        AiAgentCheckpoint approved = row(7L, USER_1, "apr_7", "executeReadOnlySql",
                AgentCheckpointService.STATE_APPROVED_PENDING_RESUME, "{\"sql\":\"SELECT 1\"}", null);
        when(mapper.selectOne(any())).thenReturn(approved);
        AtomicInteger updateSeq = new AtomicInteger(0);
        when(mapper.update(any(), any())).thenAnswer(inv -> updateSeq.incrementAndGet() <= 2 ? 1 : 0);
        String longError = "x".repeat(600);
        when(agentTools.executeReadOnlySql(anyString())).thenThrow(new RuntimeException(longError));

        Map<String, Object> result = service.resumeApproved(USER_1, "chk_7");

        assertEquals(AgentCheckpointService.STATE_RESUME_FAILED, result.get("state"));
        String msg = (String) result.get("result");
        // Friendly message = fixed prefix + truncated(500) + ellipsis, stays bounded.
        assertTrue(msg.length() <= 520, "error message stays bounded: " + msg.length());
        // claim CAS + RESUME_FAILED CAS
        ArgumentCaptor<com.baomidou.mybatisplus.core.conditions.Wrapper<AiAgentCheckpoint>> updateCaptor =
                ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.Wrapper.class);
        verify(mapper, times(2)).update(any(), updateCaptor.capture());
        String failedUpdateSql = updateCaptor.getAllValues().get(1).getSqlSet();
        assertTrue(failedUpdateSql.contains("last_error"));
        assertNull(ToolContextHolder.currentUserId());
    }

    @Test
    void nonWhitelistedToolIsNotTracked() {
        AiAgentCheckpoint result = service.createWaitingApproval(USER_1, 77L, "apr_8",
                "executeWriteSql", "{}", null);
        assertNull(result);
        verify(mapper, never()).insert(any(AiAgentCheckpoint.class));
        assertFalse(AgentCheckpointService.isResumableTool("executeWriteSql"));
        assertTrue(AgentCheckpointService.isResumableTool("executeReadOnlySql"));
    }

    @Test
    void sweepExpiresStaleBatch() {
        AiAgentCheckpoint stale1 = row(8L, USER_1, "apr_8", "executeReadOnlySql",
                AgentCheckpointService.STATE_WAITING_APPROVAL, "{}", LocalDateTime.now().minusMinutes(5));
        AiAgentCheckpoint stale2 = row(9L, USER_1, "apr_9", "getCurrentTime",
                AgentCheckpointService.STATE_APPROVED_PENDING_RESUME, "{}", LocalDateTime.now().minusMinutes(2));
        when(mapper.selectList(any())).thenReturn(List.of(stale1, stale2));
        when(mapper.update(any(), any())).thenReturn(1);

        service.sweepExpired();

        verify(mapper, times(2)).update(any(), any());
    }

    @Test
    void listMineClampsLimitAndScopesToUser() {
        when(mapper.selectList(any())).thenReturn(List.of());
        service.listMine(USER_1, null, 500);
        ArgumentCaptor<com.baomidou.mybatisplus.core.conditions.Wrapper<AiAgentCheckpoint>> captor =
                ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.Wrapper.class);
        verify(mapper).selectList(captor.capture());
        assertTrue(captor.getValue().getSqlSegment().contains("LIMIT 100"));
    }

    @Test
    void missingApprovalResolutionIsNoOp() {
        when(mapper.selectOne(any())).thenReturn(null);
        assertNull(service.onApprovalResolved("apr_missing", true, "n"));
        verify(mapper, never()).update(any(), any());
    }
}
