package com.agent.platform.service;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.dto.ChatRequest;
import com.agent.platform.entity.AiAgent;
import com.agent.platform.entity.AiModelProvider;
import com.agent.platform.entity.AiSession;
import com.agent.platform.tool.AgentTools;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.codec.ServerSentEvent;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Reliability coverage:
 *  - assembly failures surface as a single SSE `error` event (not a synchronous MVC exception)
 *  - a second concurrent turn on the same session fails fast with code 4090 and never reaches LLM
 *  - error classification maps Reactor timeouts to a friendly message
 */
class ChatTurnReliabilityTest {

    private AgentService agentService;
    private ModelProviderService providerService;
    private DynamicChatModelFactory chatModelFactory;
    private HistoryService historyService;
    private KnowledgeBaseService kbService;
    private McpClientService mcpClientService;
    private ToolLogService toolLogService;
    private HitlApprovalService hitlApprovalService;
    private AgentTools agentTools;
    private SessionTurnLockRegistry lockRegistry;
    private ChatService chatService;

    @BeforeEach
    void setUp() {
        agentService = mock(AgentService.class);
        providerService = mock(ModelProviderService.class);
        chatModelFactory = mock(DynamicChatModelFactory.class);
        historyService = mock(HistoryService.class);
        kbService = mock(KnowledgeBaseService.class);
        mcpClientService = mock(McpClientService.class);
        toolLogService = mock(ToolLogService.class);
        hitlApprovalService = mock(HitlApprovalService.class);
        agentTools = mock(AgentTools.class);
        lockRegistry = new SessionTurnLockRegistry();
        chatService = new ChatService(agentService, providerService, chatModelFactory, historyService,
                kbService, mcpClientService, toolLogService, hitlApprovalService, agentTools,
                new ObjectMapper(), lockRegistry);
    }

    private ChatRequest request(Long sessionId) {
        ChatRequest req = new ChatRequest();
        req.setMessage("你好，帮我查一下");
        req.setSessionId(sessionId);
        req.setAgentId(10L);
        return req;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> dataOf(ServerSentEvent<Object> event) {
        return (Map<String, Object>) event.data();
    }

    @Test
    void businessExceptionDuringAssemblyEmitsErrorEventWithoutPersisting() {
        when(agentService.resolveForChat(7L, 10L))
                .thenThrow(new BusinessException(ErrorCode.FORBIDDEN, "无权访问该智能体"));

        List<ServerSentEvent<Object>> events = chatService.chatStream(7L, request(null)).collectList().block();

        assertNotNull(events);
        assertEquals(1, events.size());
        assertEquals("error", events.get(0).event());
        assertEquals(403, dataOf(events.get(0)).get("code"));
        assertEquals("无权访问该智能体", dataOf(events.get(0)).get("message"));

        verify(historyService, never()).appendUserMessage(any(), any(), any(), any(), any());
        verify(chatModelFactory, never()).createChatClient(any(), any(), any());
    }

    @Test
    void genericAssemblyFailureEmitsGenericErrorEvent() {
        when(agentService.resolveForChat(7L, 10L)).thenThrow(new IllegalStateException("boom"));

        List<ServerSentEvent<Object>> events = chatService.chatStream(7L, request(null)).collectList().block();

        assertEquals(1, events.size());
        assertEquals("error", events.get(0).event());
        assertEquals(5001, dataOf(events.get(0)).get("code"));
        assertEquals("模型请求异常，请稍后重试", dataOf(events.get(0)).get("message"));
        verify(historyService, never()).appendUserMessage(any(), any(), any(), any(), any());
    }

    @Test
    void secondConcurrentTurnOnSameSessionRejectedWithConflictCode() {
        AiAgent agent = new AiAgent();
        agent.setId(10L);
        agent.setName("测试智能体");
        agent.setMaxHistory(20);
        AiModelProvider provider = new AiModelProvider();
        provider.setName("qwen");
        provider.setDefaultModel("qwen-plus");
        AiSession session = new AiSession();
        session.setId(100L);
        session.setUserId(7L);

        when(agentService.resolveForChat(7L, 10L)).thenReturn(agent);
        when(providerService.resolveProvider(eq(7L), any())).thenReturn(provider);
        when(historyService.getOwnedSession(7L, 100L)).thenReturn(session);

        // First turn still holds the lock when the second request arrives.
        assertTrue(lockRegistry.tryAcquire(7L, 100L));

        List<ServerSentEvent<Object>> events = chatService.chatStream(7L, request(100L)).collectList().block();

        assertEquals(1, events.size());
        assertEquals("error", events.get(0).event());
        assertEquals(SessionTurnLockRegistry.TURN_IN_PROGRESS_CODE, dataOf(events.get(0)).get("code"));
        assertEquals("当前会话正在生成回复，请稍后再试", dataOf(events.get(0)).get("message"));

        // Must not persist the user message or touch the LLM for the rejected second turn.
        verify(historyService, never()).appendUserMessage(any(), any(), any(), any(), any());
        verify(chatModelFactory, never()).createChatClient(any(), any(), any());
        // The original lock is still held (release belongs to the first turn's doFinally).
        assertTrue(lockRegistry.isActive(7L, 100L));
    }

    @Test
    void timeoutExceptionIsMappedToFriendlyMessage() {
        assertEquals("模型响应超时，请稍后重试",
                chatService.friendlyErrorMessage(new TimeoutException("timed out")));

        BusinessException be = new BusinessException(ErrorCode.MODEL_ERROR, "上游模型 500");
        assertEquals("上游模型 500", chatService.friendlyErrorMessage(be));

        assertEquals("模型请求异常", chatService.friendlyErrorMessage(new RuntimeException()));
    }
}
