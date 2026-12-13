package com.agent.platform.service;

import com.agent.platform.entity.AiApprovalRequest;
import com.agent.platform.mapper.ApprovalRequestMapper;
import com.agent.platform.tool.ObservableToolCallback;
import com.agent.platform.tool.ToolExecutionContext;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.http.codec.ServerSentEvent;
import reactor.core.publisher.Sinks;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class HitlApprovalServiceTest {

    @Test
    void shouldPauseExecuteAndEmitEventsWhenApproved() throws Exception {
        ApprovalRequestMapper mapper = mock(ApprovalRequestMapper.class);
        ConcurrentHashMap<String, AiApprovalRequest> store = new ConcurrentHashMap<>();
        when(mapper.insert(any(AiApprovalRequest.class))).thenAnswer(inv -> {
            AiApprovalRequest r = inv.getArgument(0);
            store.put(r.getId(), r);
            return 1;
        });
        when(mapper.selectById(anyString())).thenAnswer(inv -> store.get(inv.getArgument(0)));

        HitlApprovalService hitl = new HitlApprovalService(mapper);
        ToolLogService toolLogService = mock(ToolLogService.class);

        ToolCallback delegate = mock(ToolCallback.class);
        when(delegate.getToolDefinition()).thenReturn(DefaultToolDefinition.builder()
                .name("executeReadOnlySql").description("sql").inputSchema("{}").build());
        when(delegate.call(anyString())).thenReturn("SQL RESULT: 10 rows");

        Sinks.Many<ServerSentEvent<Object>> sink = Sinks.many().unicast().onBackpressureBuffer();
        List<ServerSentEvent<Object>> emitted = new ArrayList<>();
        sink.asFlux().subscribe(emitted::add);

        ToolExecutionContext ctx = new ToolExecutionContext(7L, 100L, "trace-1", sink);
        ObservableToolCallback cb = new ObservableToolCallback(delegate, "BUILTIN", true, ctx, toolLogService, hitl);

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<String> toolFuture = pool.submit(() -> cb.call("{\"sql\":\"SELECT 1 FROM demo_city\"}"));
            // Wait for approval_required event to be created
            String approvalId = waitForApprovalId(store);
            assertNotNull(approvalId);
            assertFalse(toolFuture.isDone(), "Tool execution must stay suspended until human approves");

            hitl.decide(7L, approvalId, true, "LGTM");
            String result = toolFuture.get(5, TimeUnit.SECONDS);

            assertEquals("SQL RESULT: 10 rows", result);
            verify(delegate, times(1)).call(anyString());
            assertTrue(emitted.stream().anyMatch(e -> "approval_required".equals(e.event())));
            assertTrue(emitted.stream().anyMatch(e -> "approval_resolved".equals(e.event())));
            assertTrue(emitted.stream().anyMatch(e -> "tool_end".equals(e.event())));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void shouldBlockToolExecutionWhenRejectedByUser() throws Exception {
        ApprovalRequestMapper mapper = mock(ApprovalRequestMapper.class);
        ConcurrentHashMap<String, AiApprovalRequest> store = new ConcurrentHashMap<>();
        when(mapper.insert(any(AiApprovalRequest.class))).thenAnswer(inv -> {
            AiApprovalRequest r = inv.getArgument(0);
            store.put(r.getId(), r);
            return 1;
        });
        when(mapper.selectById(anyString())).thenAnswer(inv -> store.get(inv.getArgument(0)));

        HitlApprovalService hitl = new HitlApprovalService(mapper);
        ToolLogService toolLogService = mock(ToolLogService.class);

        ToolCallback delegate = mock(ToolCallback.class);
        when(delegate.getToolDefinition()).thenReturn(DefaultToolDefinition.builder()
                .name("executeReadOnlySql").description("sql").inputSchema("{}").build());

        Sinks.Many<ServerSentEvent<Object>> sink = Sinks.many().unicast().onBackpressureBuffer();
        ToolExecutionContext ctx = new ToolExecutionContext(7L, 100L, "trace-2", sink);
        ObservableToolCallback cb = new ObservableToolCallback(delegate, "BUILTIN", true, ctx, toolLogService, hitl);

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<String> toolFuture = pool.submit(() -> cb.call("{\"sql\":\"SELECT * FROM demo_city\"}"));
            String approvalId = waitForApprovalId(store);
            hitl.decide(7L, approvalId, false, "暂不允许查库");

            String result = toolFuture.get(5, TimeUnit.SECONDS);
            assertTrue(result.contains("REJECTED"));
            assertTrue(result.contains("暂不允许查库"));
            verify(delegate, never()).call(anyString());
        } finally {
            pool.shutdownNow();
        }
    }

    private String waitForApprovalId(Map<String, AiApprovalRequest> store) throws InterruptedException {
        for (int i = 0; i < 50; i++) {
            if (!store.isEmpty()) return store.keySet().iterator().next();
            Thread.sleep(20);
        }
        return null;
    }
}
