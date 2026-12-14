package com.agent.platform.service;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.entity.AiApprovalRequest;
import com.agent.platform.mapper.ApprovalRequestMapper;
import com.agent.platform.tool.ObservableToolCallback;
import com.agent.platform.tool.ToolContextHolder;
import com.agent.platform.tool.ToolExecutionContext;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.codec.ServerSentEvent;
import reactor.core.publisher.Sinks;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class HitlApprovalServiceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @BeforeAll
    static void initMybatisPlusCache() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiApprovalRequest.class);
    }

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
        when(mapper.update(isNull(), any())).thenReturn(1);

        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        HitlApprovalService hitl = new HitlApprovalService(mapper, redis, MAPPER);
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
            String approvalId = waitForApprovalId(store);
            assertNotNull(approvalId);
            assertFalse(toolFuture.isDone(), "Tool execution must stay suspended until human approves");

            hitl.decide(7L, approvalId, true, "LGTM");
            String result = toolFuture.get(5, TimeUnit.SECONDS);

            assertEquals("SQL RESULT: 10 rows", result);
            verify(delegate, times(1)).call(anyString());
            verify(redis, times(1)).convertAndSend(eq(HitlApprovalService.PUBSUB_CHANNEL), contains(approvalId));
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
        when(mapper.update(isNull(), any())).thenReturn(1);

        HitlApprovalService hitl = new HitlApprovalService(mapper, null, MAPPER);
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

    @Test
    void shouldRejectConcurrentDoubleDecisionViaDbCas() {
        ApprovalRequestMapper mapper = mock(ApprovalRequestMapper.class);
        AiApprovalRequest pendingRow = new AiApprovalRequest();
        pendingRow.setId("apr_cas_001");
        pendingRow.setUserId(7L);
        pendingRow.setStatus("PENDING");
        when(mapper.selectById("apr_cas_001")).thenReturn(pendingRow);
        // Simulate another concurrent thread already winning the DB CAS update (0 rows updated)
        when(mapper.update(isNull(), any())).thenReturn(0);

        HitlApprovalService hitl = new HitlApprovalService(mapper, null, MAPPER);
        BusinessException ex = assertThrows(BusinessException.class,
                () -> hitl.decide(7L, "apr_cas_001", true, "late click"));
        assertEquals(ErrorCode.CONFLICT, ex.getErrorCode());
    }

    @Test
    void shouldWakeUpSiblingInstanceViaRedisPubSub() throws Exception {
        ApprovalRequestMapper mapper = mock(ApprovalRequestMapper.class);
        ConcurrentHashMap<String, AiApprovalRequest> store = new ConcurrentHashMap<>();
        when(mapper.insert(any(AiApprovalRequest.class))).thenAnswer(inv -> {
            AiApprovalRequest r = inv.getArgument(0);
            store.put(r.getId(), r);
            return 1;
        });
        when(mapper.selectById(anyString())).thenAnswer(inv -> store.get(inv.getArgument(0)));
        when(mapper.update(isNull(), any())).thenReturn(1);

        StringRedisTemplate redisNodeB = mock(StringRedisTemplate.class);
        HitlApprovalService nodeA = new HitlApprovalService(mapper, null, MAPPER);
        HitlApprovalService nodeB = new HitlApprovalService(mapper, redisNodeB, MAPPER);

        // Node A suspends tool thread waiting for approval
        String approvalId = nodeA.createPending(7L, 100L, "trace-cluster", "executeReadOnlySql", "BUILTIN", "{}");
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<HitlApprovalService.ApprovalDecision> awaitFuture = pool.submit(() -> nodeA.awaitDecision(approvalId, 10));
            assertFalse(awaitFuture.isDone());

            // Node B handles HTTP /decide and broadcasts decision over Redis Pub/Sub
            nodeB.decide(7L, approvalId, true, "approved-on-node-B");
            ArgumentCaptor<String> msgCaptor = ArgumentCaptor.forClass(String.class);
            verify(redisNodeB).convertAndSend(eq(HitlApprovalService.PUBSUB_CHANNEL), msgCaptor.capture());

            // Redis delivers broadcast to Node A listener -> immediately wakes Node A's CompletableFuture
            nodeA.onPubSubMessage(msgCaptor.getValue());
            HitlApprovalService.ApprovalDecision decision = awaitFuture.get(3, TimeUnit.SECONDS);

            assertTrue(decision.isApproved());
            assertEquals("APPROVED", decision.getStatus());
            assertEquals("approved-on-node-B", decision.getNote());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void shouldBindAndAlwaysClearToolContextHolderEvenOnFailure() {
        ApprovalRequestMapper mapper = mock(ApprovalRequestMapper.class);
        HitlApprovalService hitl = new HitlApprovalService(mapper, null, MAPPER);
        ToolLogService toolLogService = mock(ToolLogService.class);

        ToolCallback delegate = mock(ToolCallback.class);
        when(delegate.getToolDefinition()).thenReturn(DefaultToolDefinition.builder()
                .name("executeReadOnlySql").description("sql").inputSchema("{}").build());
        when(delegate.call(anyString())).thenAnswer(inv -> {
            assertEquals(99L, ToolContextHolder.currentUserId(), "Tenant userId must be bound inside tool execution");
            throw new IllegalStateException("simulated tool boom");
        });

        Sinks.Many<ServerSentEvent<Object>> sink = Sinks.many().unicast().onBackpressureBuffer();
        ToolExecutionContext ctx = new ToolExecutionContext(99L, 200L, "trace-tl", sink);
        ObservableToolCallback cb = new ObservableToolCallback(delegate, "BUILTIN", false, ctx, toolLogService, hitl);

        String out = cb.call("{}");
        assertTrue(out.contains("工具执行失败"));
        assertNull(ToolContextHolder.currentUserId(), "ThreadLocal tenant identity must ALWAYS be cleared in finally");
    }

    private String waitForApprovalId(Map<String, AiApprovalRequest> store) throws InterruptedException {
        for (int i = 0; i < 50; i++) {
            if (!store.isEmpty()) return store.keySet().iterator().next();
            Thread.sleep(20);
        }
        return null;
    }
}
