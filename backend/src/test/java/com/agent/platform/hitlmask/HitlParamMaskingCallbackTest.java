package com.agent.platform.hitlmask;

import com.agent.platform.service.HitlApprovalService;
import com.agent.platform.service.ToolLogService;
import com.agent.platform.tool.ObservableToolCallback;
import com.agent.platform.tool.ToolExecutionContext;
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

/**
 * Verifies that SSE {@code tool_start} / {@code approval_required} payloads and the session
 * {@code recordToolCall} snapshot carry masked params, while the actual delegate still receives the
 * original unmasked input.
 */
class HitlParamMaskingCallbackTest {

    private static final String SECRETS_INPUT =
            "{\"cityName\":\"武汉\",\"password\":\"P@ssw0rd!23\",\"token\":\"sk-abcdef123456\","
                    + "\"nested\":{\"apiKey\":\"k-9999\"},\"Authorization\":\"Bearer abc123token\"}";

    private List<ServerSentEvent<Object>> events;

    private ToolExecutionContext newCtx() {
        events = new CopyOnWriteArrayList<>();
        Sinks.Many<ServerSentEvent<Object>> sink = Sinks.many().unicast().onBackpressureBuffer();
        sink.asFlux().subscribe(events::add);
        return new ToolExecutionContext(99L, 200L, "trace-mask", sink);
    }

    private ToolCallback delegate(String name) {
        ToolCallback d = mock(ToolCallback.class);
        when(d.getToolDefinition()).thenReturn(DefaultToolDefinition.builder()
                .name(name).description("desc").inputSchema("{}").build());
        when(d.call(anyString())).thenReturn("RESULT-OK");
        return d;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> eventPayload(String eventName) {
        return events.stream()
                .filter(e -> eventName.equals(e.event()))
                .map(e -> (Map<String, Object>) e.data())
                .findFirst()
                .orElseThrow(() -> new AssertionError("missing event " + eventName));
    }

    @Test
    void toolStartAndSnapshotMaskSecretsButDelegateGetsOriginalInput() {
        ToolCallback d = delegate("queryCityInfo");
        ToolExecutionContext ctx = newCtx();
        ObservableToolCallback cb = new ObservableToolCallback(d, "BUILTIN", false, ctx,
                mock(ToolLogService.class), null);

        String out = cb.call(SECRETS_INPUT);
        assertEquals("RESULT-OK", out);

        // tool_start.params masked
        Map<String, Object> start = eventPayload("tool_start");
        String params = String.valueOf(start.get("params"));
        assertMasked(params);
        assertEquals("queryCityInfo", start.get("toolName"));
        assertTrue(start.containsKey("callId"));

        // Session snapshot (recordToolCall) masked
        assertEquals(1, ctx.getToolCalls().size());
        String snapshot = ctx.getToolCalls().get(0).getParams();
        assertMasked(snapshot);

        // Delegate received the ORIGINAL unmasked input.
        ArgumentCaptor<String> inputCaptor = ArgumentCaptor.forClass(String.class);
        verify(d).call(inputCaptor.capture());
        assertEquals(SECRETS_INPUT, inputCaptor.getValue());
    }

    @Test
    void approvalRequiredEventMasksParamsAndKeepsEventKeys() {
        HitlApprovalService hitl = mock(HitlApprovalService.class);
        when(hitl.createPending(any(), any(), any(), anyString(), anyString(), anyString()))
                .thenReturn("apr_mask_1");
        when(hitl.awaitDecision(eq("apr_mask_1"), anyInt()))
                .thenReturn(new HitlApprovalService.ApprovalDecision(true, "APPROVED", "ok"));

        ToolCallback d = delegate("executeReadOnlySql");
        ToolExecutionContext ctx = newCtx();
        ObservableToolCallback cb = new ObservableToolCallback(d, "BUILTIN", true, ctx,
                mock(ToolLogService.class), hitl);

        String out = cb.call(SECRETS_INPUT);
        assertEquals("RESULT-OK", out);

        Map<String, Object> apr = eventPayload("approval_required");
        assertEquals("apr_mask_1", apr.get("approvalId"));
        assertEquals("executeReadOnlySql", apr.get("toolName"));
        assertTrue(apr.containsKey("callId"));
        assertTrue(apr.containsKey("timeoutSeconds"));
        assertMasked(String.valueOf(apr.get("params")));
    }

    @Test
    void rejectedPathSnapshotStillMasked() {
        HitlApprovalService hitl = mock(HitlApprovalService.class);
        when(hitl.createPending(any(), any(), any(), anyString(), anyString(), anyString()))
                .thenReturn("apr_mask_2");
        when(hitl.awaitDecision(eq("apr_mask_2"), anyInt()))
                .thenReturn(new HitlApprovalService.ApprovalDecision(false, "REJECTED", "not allowed"));

        ToolCallback d = delegate("executeReadOnlySql");
        ToolExecutionContext ctx = newCtx();
        ObservableToolCallback cb = new ObservableToolCallback(d, "BUILTIN", true, ctx,
                mock(ToolLogService.class), hitl);

        cb.call(SECRETS_INPUT);

        assertEquals(1, ctx.getToolCalls().size());
        assertMasked(ctx.getToolCalls().get(0).getParams());
    }

    private static void assertMasked(String params) {
        assertFalse(params.contains("P@ssw0rd!23"), "plaintext password: " + params);
        assertFalse(params.contains("sk-abcdef123456"), "plaintext token: " + params);
        assertFalse(params.contains("k-9999"), "plaintext apiKey: " + params);
        assertFalse(params.contains("abc123token"), "plaintext bearer: " + params);
        assertTrue(params.contains("******"), "mask placeholder missing: " + params);
        assertTrue(params.contains("武汉"), "non-sensitive value must survive: " + params);
    }
}
