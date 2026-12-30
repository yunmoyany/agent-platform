package com.agent.platform.perfsse;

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
 * Builds a {@link ChatService} wired to an in-memory {@link FakeChatModel} with all infrastructure
 * collaborators mocked. Used by the SSE concurrency / cancel / MCP pool stress tests. No Spring
 * context, no database, no network.
 */
final class PerfFixture {

    final ChatService chatService;
    final FakeChatModel model;
    final AgentService agentService;
    final HistoryService historyService;
    final DynamicChatModelFactory chatModelFactory;
    final HitlApprovalService hitlApprovalService;
    final ToolLogService toolLogService;
    final SessionTurnLockRegistry lockRegistry;
    final Map<Long, AiSession> sessions = new ConcurrentHashMap<>();

    private PerfFixture(FakeChatModel model,
                        AgentService agentService,
                        ModelProviderService providerService,
                        DynamicChatModelFactory chatModelFactory,
                        HistoryService historyService,
                        KnowledgeBaseService kbService,
                        McpClientService mcpClientService,
                        ToolLogService toolLogService,
                        HitlApprovalService hitlApprovalService,
                        AgentTools agentTools,
                        SessionTurnLockRegistry lockRegistry,
                        AiAgent agent,
                        AiModelProvider provider) {
        this.model = model;
        this.agentService = agentService;
        this.historyService = historyService;
        this.chatModelFactory = chatModelFactory;
        this.hitlApprovalService = hitlApprovalService;
        this.toolLogService = toolLogService;
        this.lockRegistry = lockRegistry;
        this.chatService = new ChatService(agentService, providerService, chatModelFactory, historyService,
                kbService, mcpClientService, toolLogService, hitlApprovalService, agentTools,
                new ObjectMapper(), lockRegistry);
    }

    static PerfFixture create(int chunks) {
        return create(chunks, 0);
    }

    static PerfFixture create(int chunks, long completionDelayMillis) {
        FakeChatModel model = new FakeChatModel(chunks, completionDelayMillis);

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
        agent.setName("perf-agent");
        agent.setMaxHistory(20);
        agent.setSystemPrompt("perf");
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
        when(providerService.resolveProvider(any(), any())).thenReturn(provider);

        PerfFixture fixture = new PerfFixture(model, agentService, providerService, chatModelFactory,
                historyService, kbService, mcpClientService, toolLogService, hitlApprovalService,
                agentTools, lockRegistry, agent, provider);

        when(historyService.getOwnedSession(any(), any())).thenAnswer(inv -> {
            Long userId = inv.getArgument(0);
            Long sessionId = inv.getArgument(1);
            return fixture.sessions.computeIfAbsent(sessionId, id -> {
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

        return fixture;
    }

    ChatRequest request(Long sessionId, String message) {
        ChatRequest req = new ChatRequest();
        req.setSessionId(sessionId);
        req.setAgentId(10L);
        req.setMessage(message);
        return req;
    }
}
