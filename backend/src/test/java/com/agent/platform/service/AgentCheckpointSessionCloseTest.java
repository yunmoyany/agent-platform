package com.agent.platform.service;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.entity.AiAgentCheckpoint;
import com.agent.platform.entity.AiMessage;
import com.agent.platform.mapper.AgentCheckpointMapper;
import com.agent.platform.mapper.MessageMapper;
import com.agent.platform.tool.AgentTools;
import com.agent.platform.tool.ToolContextHolder;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Closed-loop coverage for resumed checkpoint results: after a successful one-shot CAS resume the
 * tool result is written back to the source session conversation, exactly once, ownership-scoped,
 * and a write failure must not roll back the already-{@code RESUMED} resume.
 */
class AgentCheckpointSessionCloseTest {

    private static final Long OWNER = 1001L;
    private static final Long FOREIGN = 1002L;
    private static final Long SESSION_ID = 77L;

    @BeforeAll
    static void initMybatisPlusLambdaCache() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""),
                AiAgentCheckpoint.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""),
                AiMessage.class);
    }

    private AgentCheckpointMapper mapper;
    private AgentTools agentTools;
    private HistoryService historyService;
    private MessageMapper messageMapper;
    private AgentCheckpointService service;

    @BeforeEach
    void setUp() {
        mapper = mock(AgentCheckpointMapper.class);
        agentTools = mock(AgentTools.class);
        historyService = mock(HistoryService.class);
        messageMapper = mock(MessageMapper.class);
        service = new AgentCheckpointService(mapper, agentTools, historyService, new ObjectMapper(),
                24L, 200, true);
        service.setMessageMapper(messageMapper);
        ToolContextHolder.clear();
    }

    @AfterEach
    void tearDown() {
        ToolContextHolder.clear();
    }

    private AiAgentCheckpoint approvedRow(Long id, Long userId, String toolName, String key) {
        AiAgentCheckpoint row = new AiAgentCheckpoint();
        row.setId(id);
        row.setUserId(userId);
        row.setSessionId(SESSION_ID);
        row.setCheckpointKey(key);
        row.setToolName(toolName);
        row.setParamsJson("{\"sql\":\"SELECT 1\"}");
        row.setState(AgentCheckpointService.STATE_APPROVED_PENDING_RESUME);
        row.setExpireAt(LocalDateTime.now().plusHours(1));
        return row;
    }

    @Test
    void resumeSuccessWritesOneOwnedSessionMessageWithSourceMarker() {
        AiAgentCheckpoint row = approvedRow(1L, OWNER, "executeReadOnlySql", "chk_deadbeef0001");
        when(mapper.selectOne(any())).thenReturn(row);
        when(mapper.update(any(), any())).thenReturn(1);
        when(messageMapper.selectCount(any())).thenReturn(0L);
        when(agentTools.executeReadOnlySql(anyString())).thenReturn("SQL 执行成功（1 行）");

        Map<String, Object> result = service.resumeApproved(OWNER, "chk_deadbeef0001");

        assertEquals(AgentCheckpointService.STATE_RESUMED, result.get("state"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Wrapper<AiMessage>> queryCaptor = ArgumentCaptor.forClass(Wrapper.class);
        verify(messageMapper).selectCount(queryCaptor.capture());
        String segment = queryCaptor.getValue().getSqlSegment();
        assertTrue(segment.contains("session_id"), "idempotency check scoped to session: " + segment);
        assertTrue(segment.contains("user_id"), "idempotency check scoped to user: " + segment);
        assertTrue(segment.contains("role"), "idempotency check scoped to assistant role: " + segment);

        ArgumentCaptor<String> contentCaptor = ArgumentCaptor.forClass(String.class);
        verify(historyService, times(1)).appendAssistantMessage(
                eq(OWNER), eq(SESSION_ID), contentCaptor.capture(),
                eq(null), eq(null), eq(0), eq(0), eq(0L));
        String content = contentCaptor.getValue();
        assertTrue(content.contains("恢复执行"), "content must label resumed source: " + content);
        assertTrue(content.contains("executeReadOnlySql"), "content must name the tool: " + content);
        assertTrue(content.contains("chk_deadbeef0001"), "content must carry the checkpoint key: " + content);
        assertTrue(content.contains("cp-deadbeef0001"), "content must carry the idempotency marker: " + content);
        assertTrue(content.contains("SQL 执行成功（1 行）"), "content must carry the result summary: " + content);
    }

    @Test
    void alreadyPersistedMarkerDoesNotWriteDuplicateSessionMessage() {
        AiAgentCheckpoint row = approvedRow(2L, OWNER, "executeReadOnlySql", "chk_deadbeef0002");
        when(mapper.selectOne(any())).thenReturn(row);
        when(mapper.update(any(), any())).thenReturn(1);
        // A previous attempt already persisted the resumed result.
        when(messageMapper.selectCount(any())).thenReturn(1L);
        when(agentTools.executeReadOnlySql(anyString())).thenReturn("ok");

        Map<String, Object> result = service.resumeApproved(OWNER, "chk_deadbeef0002");

        assertEquals(AgentCheckpointService.STATE_RESUMED, result.get("state"));
        verify(historyService, never()).appendAssistantMessage(any(), any(), anyString(),
                any(), any(), anyInt(), anyInt(), anyLong());
        // The tool still ran exactly once under the one-shot CAS.
        verify(agentTools, times(1)).executeReadOnlySql(anyString());
    }

    @Test
    void foreignUserResumeRejectsBeforeAnySessionWrite() {
        when(mapper.selectOne(any())).thenReturn(null);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.resumeApproved(FOREIGN, "chk_deadbeef0003"));
        assertEquals(ErrorCode.NOT_FOUND, ex.getErrorCode());

        verifyNoInteractions(historyService);
        verifyNoInteractions(messageMapper);
        verifyNoInteractions(agentTools);
    }

    @Test
    void sessionMessageWriteFailureDoesNotBreakResumedSuccess() {
        AiAgentCheckpoint row = approvedRow(3L, OWNER, "executeReadOnlySql", "chk_deadbeef0004");
        when(mapper.selectOne(any())).thenReturn(row);
        when(mapper.update(any(), any())).thenReturn(1);
        when(messageMapper.selectCount(any())).thenReturn(0L);
        when(agentTools.executeReadOnlySql(anyString())).thenReturn("SQL 执行成功（1 行）");
        doThrow(new RuntimeException("history store down"))
                .when(historyService).appendAssistantMessage(any(), any(), anyString(),
                any(), any(), anyInt(), anyInt(), anyLong());

        Map<String, Object> result = assertDoesNotThrow(
                () -> service.resumeApproved(OWNER, "chk_deadbeef0004"));

        assertEquals(AgentCheckpointService.STATE_RESUMED, result.get("state"));
        assertEquals("SQL 执行成功（1 行）", result.get("result"));
    }

    @Test
    void toolFailurePersistsResumeFailedAndNeverWritesSessionMessage() {
        AiAgentCheckpoint row = approvedRow(4L, OWNER, "executeReadOnlySql", "chk_deadbeef0005");
        when(mapper.selectOne(any())).thenReturn(row);
        when(mapper.update(any(), any())).thenReturn(1);
        when(agentTools.executeReadOnlySql(anyString())).thenThrow(new RuntimeException("boom"));

        Map<String, Object> result = service.resumeApproved(OWNER, "chk_deadbeef0005");

        assertEquals(AgentCheckpointService.STATE_RESUME_FAILED, result.get("state"));
        verify(historyService, never()).appendAssistantMessage(any(), any(), anyString(),
                any(), any(), anyInt(), anyInt(), anyLong());
    }

    @Test
    void legacyConstructorWithoutMessageMapperWritesWithoutNpe() {
        AiAgentCheckpoint row = approvedRow(5L, OWNER, "getCurrentTime", "chk_deadbeef0006");
        when(mapper.selectOne(any())).thenReturn(row);
        when(mapper.update(any(), any())).thenReturn(1);
        when(agentTools.getCurrentTime()).thenReturn("2026-12-30 10:00:00");

        // Old 7-arg constructor, message mapper never injected: idempotency check disabled.
        AgentCheckpointService legacy = new AgentCheckpointService(mapper, agentTools,
                historyService, new ObjectMapper(), 24L, 200, true);

        Map<String, Object> result = legacy.resumeApproved(OWNER, "chk_deadbeef0006");

        assertEquals(AgentCheckpointService.STATE_RESUMED, result.get("state"));
        verify(historyService, times(1)).appendAssistantMessage(
                eq(OWNER), eq(SESSION_ID), anyString(), eq(null), eq(null), eq(0), eq(0), eq(0L));
    }
}
