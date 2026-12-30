package com.agent.platform.tool;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.common.ErrorTextSanitizer;
import com.agent.platform.service.HitlApprovalService;
import com.agent.platform.service.ToolLogService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.http.codec.ServerSentEvent;
import reactor.core.publisher.Sinks;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ObservableToolCallbackErrorMaskTest {

    private ToolCallback failingDelegate(String name, Throwable t) {
        ToolCallback d = mock(ToolCallback.class);
        when(d.getToolDefinition()).thenReturn(DefaultToolDefinition.builder()
                .name(name).description("desc").inputSchema("{}").build());
        when(d.call(anyString())).thenThrow(t);
        return d;
    }

    @Test
    void genericRuntimeExceptionNeverLeaksRawMessageToModelSseOrAuditLog() {
        String nasty = "org.springframework.jdbc.BadSqlGrammarException: jdbc:mysql://10.2.3.4:3306/prod_db?user=root "
                + "Table 'secret_finance' doesn't exist at C:\\Users\\Admin\\app.jar";
        ToolCallback d = failingDelegate("executeReadOnlySql", new RuntimeException(nasty));
        ToolLogService logService = mock(ToolLogService.class);
        List<ServerSentEvent<Object>> events = new CopyOnWriteArrayList<>();
        Sinks.Many<ServerSentEvent<Object>> sink = Sinks.many().unicast().onBackpressureBuffer();
        sink.asFlux().subscribe(events::add);
        ToolExecutionContext ctx = new ToolExecutionContext(99L, 200L, "trace-mask", sink);

        ObservableToolCallback cb = new ObservableToolCallback(d, "BUILTIN", false, ctx, logService, null);
        String out = cb.call("{\"sql\":\"select 1\"}");

        assertTrue(out.startsWith("[TOOL_ERROR]") && out.contains("工具执行失败"), out);
        assertFalse(out.contains("10.2.3.4"));
        assertFalse(out.contains("jdbc:mysql"));
        assertFalse(out.contains("secret_finance"));
        assertFalse(out.contains("C:\\Users"));
        assertNull(ToolContextHolder.currentUserId(), "ThreadLocal must be cleared on exception");

        // Check SSE tool_end payload
        ServerSentEvent<Object> endEvent = events.stream()
                .filter(e -> "tool_end".equals(e.event())).reduce((a, b) -> b).orElseThrow();
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) endEvent.data();
        assertEquals("ERROR", body.get("status"));
        String sseErr = String.valueOf(body.get("errorMessage"));
        assertFalse(sseErr.contains("10.2.3.4") || sseErr.contains("jdbc:mysql") || sseErr.contains("secret_finance"), sseErr);

        // Check DB audit record errorMessage param
        ArgumentCaptor<String> errCaptor = ArgumentCaptor.forClass(String.class);
        verify(logService, times(1)).record(any(), any(), any(), any(), any(), any(), any(), any(),
                eq("ERROR"), errCaptor.capture(), anyLong());
        assertFalse(errCaptor.getValue().contains("10.2.3.4") || errCaptor.getValue().contains("jdbc:mysql"));
    }

    @Test
    void businessExceptionKeepsCuratedMessageButScrubsEmbeddedUrlsAndSecrets() {
        ToolCallback d = failingDelegate("searchKnowledgeBase",
                new BusinessException(ErrorCode.MCP_ERROR, "连接 https://qdrant-internal:6333/collections 失败 api_key=sk-live-999"));
        ToolExecutionContext ctx = new ToolExecutionContext(99L, 200L, "trace-mcp", Sinks.many().unicast().onBackpressureBuffer());
        ObservableToolCallback cb = new ObservableToolCallback(d, "MCP", false, ctx, mock(ToolLogService.class), mock(HitlApprovalService.class));

        String out = cb.call("{}");
        assertTrue(out.startsWith("[MCP_ERROR]"), out);
        assertTrue(out.contains("失败"), out);
        assertFalse(out.contains("qdrant-internal"), out);
        assertFalse(out.contains("6333"), out);
        assertFalse(out.contains("sk-live-999"), out);
    }

    @Test
    void errorTextSanitizerLeavesPlainBusinessMessagesIntact() {
        assertEquals("无权访问该智能体", ErrorTextSanitizer.scrubSensitive("无权访问该智能体", "fallback"));
        assertEquals("上游模型 500", ErrorTextSanitizer.scrubSensitive("上游模型 500", "fallback"));
        assertEquals("mcp connect timeout", ErrorTextSanitizer.scrubSensitive("mcp connect timeout", "fallback"));
    }
}
