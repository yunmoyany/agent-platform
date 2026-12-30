package com.agent.platform.service;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.dto.ChatRequest;
import com.agent.platform.tool.AgentTools;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.codec.ServerSentEvent;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ChatFriendlyErrorSanitizeTest {

    private ChatService newChatService(AgentService agentService) {
        return new ChatService(agentService, mock(ModelProviderService.class), mock(DynamicChatModelFactory.class),
                mock(HistoryService.class), mock(KnowledgeBaseService.class), mock(McpClientService.class),
                mock(ToolLogService.class), mock(HitlApprovalService.class), mock(AgentTools.class),
                new ObjectMapper(), new SessionTurnLockRegistry());
    }

    @Test
    void friendlyErrorMessageDoesNotExposeInternalHostPortsOrUrlsFromGenericRuntimeErrors() {
        ChatService cs = newChatService(mock(AgentService.class));

        String internal = cs.friendlyErrorMessage(new RuntimeException(
                "Connection refused: http://10.20.30.40:6333/qdrant Authorization: Bearer sk-secret-key-123"));
        assertFalse(internal.contains("10.20.30.40"), internal);
        assertFalse(internal.contains("6333"), internal);
        assertFalse(internal.contains("sk-secret-key-123"), internal);

        // Existing explicit contracts preserved
        assertEquals("模型响应超时，请稍后重试", cs.friendlyErrorMessage(new TimeoutException("timed out")));
        assertEquals("上游模型 500", cs.friendlyErrorMessage(new BusinessException(ErrorCode.MODEL_ERROR, "上游模型 500")));
        assertEquals("模型请求异常", cs.friendlyErrorMessage(new RuntimeException()));
    }

    @Test
    void chatStreamAssemblyBusinessExceptionWithEmbeddedUrlIsScrubbedInSseErrorEvent() {
        AgentService agentService = mock(AgentService.class);
        when(agentService.resolveForChat(7L, 10L)).thenThrow(new BusinessException(
                ErrorCode.MCP_ERROR, "MCP 连接 http://mcp-internal.svc.cluster.local:8080/sse?token=tok-abc123 超时"));
        ChatService cs = newChatService(agentService);
        ChatRequest req = new ChatRequest();
        req.setMessage("hi");
        req.setAgentId(10L);

        List<ServerSentEvent<Object>> events = cs.chatStream(7L, req).collectList().block();
        assertNotNull(events);
        assertEquals(1, events.size());
        assertEquals("error", events.get(0).event());
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) events.get(0).data();
        String msg = String.valueOf(data.get("message"));
        assertFalse(msg.contains("mcp-internal.svc.cluster.local"), msg);
        assertFalse(msg.contains("tok-abc123"), msg);
        assertFalse(msg.contains("8080"), msg);
    }
}
