package com.agent.platform.ssebackpressure;

import com.agent.platform.dto.ChatRequest;
import com.agent.platform.entity.AiAgent;
import com.agent.platform.entity.AiMessage;
import com.agent.platform.entity.AiModelProvider;
import com.agent.platform.entity.AiSession;
import com.agent.platform.service.AgentService;
import com.agent.platform.service.ChatService;
import com.agent.platform.service.DynamicChatModelFactory;
import com.agent.platform.service.HistoryService;
import com.agent.platform.service.HitlApprovalService;
import com.agent.platform.service.KnowledgeBaseService;
import com.agent.platform.service.McpClientService;
import com.agent.platform.service.ModelProviderService;
import com.agent.platform.service.SessionTurnLockRegistry;
import com.agent.platform.service.ToolLogService;
import com.agent.platform.tool.AgentTools;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.chat.client.ChatClient;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Wires a {@link ChatService} to the in-memory {@link ControllableChatModel} with every other
 * collaborator mocked. No Spring context, no database, no Redis, no network.
 *
 * <p>Modeled on the perfsse package fixture (kept independent because that one is package-private).
 */
final class SseFixture {

    final ChatService chatService;
    final ControllableChatModel model;
    final HistoryService historyService;
    final SessionTurnLockRegistry lockRegistry;

    private SseFixture(ChatService chatService,
                        ControllableChatModel model,
                        HistoryService historyService,
                        SessionTurnLockRegistry lockRegistry) {
        this.chatService = chatService;
        this.model = model;
        this.historyService = historyService;
        this.lockRegistry = lockRegistry;
    }

    static SseFixture create(int chunks) {
        return create(chunks, null);
    }

    static SseFixture create(int chunks, Throwable failure) {
        ControllableChatModel model = new ControllableChatModel(chunks, failure);

        AgentService agentService = mock(AgentService.class);
        ModelProviderService providerService = mock(ModelProviderService.class);
        DynamicChatModelFactory chatModelFactory = mock(DynamicChatModelFactory.class);
        HistoryService historyService = mock(HistoryService.class);
        KnowledgeBaseService kbService = mock(KnowledgeBaseService.class);
        McpClientService mcpClientService = mock(McpClientService.class);
        ToolLogService toolLogService = mock(ToolLogService.class);
        HitlApprovalService hitlApprovalService = mock(HitlApprovalService.class);
        AgentTools agentTools = mock(AgentTools.class);
        SessionTurnLockRegistry lockRegistry = new SessionTurnLockRegistry();

        AiAgent agent = new AiAgent();
        agent.setId(10L);
        agent.setName("sse-fixture-agent");
        agent.setMaxHistory(20);
        agent.setSystemPrompt("fixture");
        agent.setProviderId(1L);
        agent.setModelName("fake-model");
        agent.setEnabledToolsJson("[]");
        agent.setApprovalToolsJson("[]");
        agent.setKbIdsJson("[]");
        agent.setMcpServerIdsJson("[]");
        agent.setRagTopK(5);
        agent.setRagThreshold(0.35);

        AiModelProvider provider = new AiModelProvider();
        provider.setId(1L);
        provider.setName("fake-provider");
        provider.setDefaultModel("fake-model");

        when(agentService.resolveForChat(any(), any())).thenReturn(agent);
        when(agentService.parseStringList(any())).thenReturn(List.of());
        when(agentService.parseLongList(any())).thenReturn(List.of());
        when(providerService.resolveProvider(any(), any())).thenReturn(provider);

        Map<Long, AiSession> sessions = new ConcurrentHashMap<>();
        when(historyService.getOwnedSession(any(), any())).thenAnswer(inv -> {
            Long userId = inv.getArgument(0);
            Long sessionId = inv.getArgument(1);
            return sessions.computeIfAbsent(sessionId, id -> {
                AiSession s = new AiSession();
                s.setId(id);
                s.setUserId(userId);
                return s;
            });
        });
        when(historyService.createSession(any(), any(), any())).thenAnswer(inv -> {
            Long userId = inv.getArgument(0);
            AiSession s = new AiSession();
            s.setId(9000L);
            s.setUserId(userId);
            return s;
        });
        AiMessage userMsg = new AiMessage();
        userMsg.setId(1L);
        when(historyService.appendUserMessage(any(), any(), any(), any(), any())).thenReturn(userMsg);
        when(historyService.buildHistory(any(), anyInt(), any())).thenReturn(List.of());
        AiMessage assistantMsg = new AiMessage();
        assistantMsg.setId(2L);
        when(historyService.appendAssistantMessage(any(), any(), any(), any(), any(),
                anyInt(), anyInt(), anyLong())).thenReturn(assistantMsg);

        when(chatModelFactory.createChatClient(any(), any(), any()))
                .thenReturn(ChatClient.builder(model).build());

        ChatService chatService = new ChatService(agentService, providerService, chatModelFactory,
                historyService, kbService, mcpClientService, toolLogService, hitlApprovalService,
                agentTools, new ObjectMapper(), lockRegistry);

        return new SseFixture(chatService, model, historyService, lockRegistry);
    }

    ChatRequest request(Long sessionId, String message) {
        ChatRequest req = new ChatRequest();
        req.setSessionId(sessionId);
        req.setAgentId(10L);
        req.setMessage(message);
        return req;
    }
}
