package com.agent.platform.tool;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.entity.AiApprovalRequest;
import com.agent.platform.mapper.ApprovalRequestMapper;
import com.agent.platform.service.HitlApprovalService;
import com.agent.platform.service.ToolLogService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.http.codec.ServerSentEvent;
import reactor.core.publisher.Sinks;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Fix coverage for P3-10 (structured, desensitized tool error prefixes) and P1-1
 * (approval ids are registered on the turn context and removed once resolved).
 */
class ObservableToolCallbackFixTest {

    @BeforeAll
    static void init() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiApprovalRequest.class);
    }

    private ToolExecutionContext newCtx() {
        Sinks.Many<ServerSentEvent<Object>> sink = Sinks.many().unicast().onBackpressureBuffer();
        sink.asFlux().subscribe(e -> { });
        return new ToolExecutionContext(99L, 200L, "trace-fix", sink);
    }

    private ToolCallback delegate(String name) {
        ToolCallback d = mock(ToolCallback.class);
        when(d.getToolDefinition()).thenReturn(DefaultToolDefinition.builder()
                .name(name).description("desc").inputSchema("{}").build());
        return d;
    }

    @Test
    void mcpErrorCarriesStructuredPrefixWithoutLeakingStack() {
        ToolCallback d = delegate("searchKnowledgeBase");
        when(d.call(anyString())).thenThrow(new BusinessException(ErrorCode.MCP_ERROR, "mcp connect timeout"));

        ToolExecutionContext ctx = newCtx();
        ObservableToolCallback cb = new ObservableToolCallback(d, "MCP", false, ctx,
                mock(ToolLogService.class), null);

        String out = cb.call("{}");
        assertTrue(out.startsWith("[MCP_ERROR]"), "prefix missing: " + out);
        assertTrue(out.contains("mcp connect timeout"));
        assertNull(ToolContextHolder.currentUserId(), "ThreadLocal must be cleared");
    }

    @Test
    void genericErrorFallsBackToToolErrorPrefix() {
        ToolCallback d = delegate("executeReadOnlySql");
        when(d.call(anyString())).thenThrow(new IllegalStateException("boom"));

        ToolExecutionContext ctx = newCtx();
        ObservableToolCallback cb = new ObservableToolCallback(d, "BUILTIN", false, ctx,
                mock(ToolLogService.class), null);

        String out = cb.call("{}");
        assertTrue(out.startsWith("[TOOL_ERROR]"), "prefix missing: " + out);
        assertNull(ToolContextHolder.currentUserId());
    }

    @Test
    void approvalIdRegisteredThenRemovedAfterApproval() throws Exception {
        ApprovalRequestMapper mapper = mock(ApprovalRequestMapper.class);
        ConcurrentHashMap<String, AiApprovalRequest> store = new ConcurrentHashMap<>();
        when(mapper.insert(any(AiApprovalRequest.class))).thenAnswer(inv -> {
            AiApprovalRequest r = inv.getArgument(0);
            store.put(r.getId(), r);
            return 1;
        });
        when(mapper.selectById(anyString())).thenAnswer(inv -> store.get(inv.getArgument(0)));
        when(mapper.update(isNull(), any())).thenReturn(1);

        HitlApprovalService hitl = new HitlApprovalService(mapper, null, new ObjectMapper());

        ToolCallback d = delegate("executeReadOnlySql");
        when(d.call(anyString())).thenReturn("SQL RESULT: 3 rows");

        ToolExecutionContext ctx = newCtx();
        ObservableToolCallback cb = new ObservableToolCallback(d, "BUILTIN", true, ctx,
                mock(ToolLogService.class), hitl);

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<String> future = pool.submit(() -> cb.call("{\"sql\":\"SELECT 1\"}"));
            String approvalId = waitForApprovalId(store);
            assertNotNull(approvalId);
            assertTrue(ctx.getPendingApprovalIds().contains(approvalId), "approval id must be registered on ctx");
            assertFalse(future.isDone());

            hitl.decide(99L, approvalId, true, "ok");
            String result = future.get(5, TimeUnit.SECONDS);

            assertEquals("SQL RESULT: 3 rows", result);
            assertTrue(ctx.getPendingApprovalIds().isEmpty(), "approval id must be removed after resolution");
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
