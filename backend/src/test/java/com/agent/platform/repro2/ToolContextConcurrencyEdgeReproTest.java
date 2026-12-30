package com.agent.platform.repro2;

import com.agent.platform.service.HybridSearchFusion;
import com.agent.platform.service.ToolLogService;
import com.agent.platform.tool.ObservableToolCallback;
import com.agent.platform.tool.ToolContextHolder;
import com.agent.platform.tool.ToolExecutionContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.http.codec.ServerSentEvent;
import reactor.core.publisher.Sinks;
import reactor.core.Disposable;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * 工具执行上下文并发安全性边界测试。
 *
 * <p>Spring AI 并行工具调用会在多个 worker 线程上同时读写同一轮次的 `toolCalls` / `citations` /
 * `pendingApprovalIds`。本测试用真实线程并发写入，断言：不抛
 * ConcurrentModificationException / ArrayIndexOutOfBoundsException，元素数量不丢失，
 * 审批 id 登记后被清理。</p>
 *
 * <p>若底层集合是普通 ArrayList 等非线程安全结构，并发写会自然出现丢元素或 CME，测试即实锤复现。</p>
 */
@Timeout(value = 20)
class ToolContextConcurrencyEdgeReproTest {

    private static final int THREADS = 16;
    private static final int PER_THREAD = 500;

    private Disposable subscription;

    @AfterEach
    void tearDownHolder() {
        ToolContextHolder.clear();
        if (subscription != null) {
            subscription.dispose();
        }
    }

    private ToolExecutionContext newContext() {
        Sinks.Many<ServerSentEvent<Object>> sink = Sinks.many().multicast().onBackpressureBuffer();
        subscription = sink.asFlux().subscribe(e -> { });
        return new ToolExecutionContext(1L, 2L, "trace-concurrency", sink);
    }

    private static HybridSearchFusion.FusedHit sampleHit(int i) {
        return new HybridSearchFusion.FusedHit(1L, 1L, "a.md", i, "chunk " + i, 0.8, 0.2, "vector");
    }

    @Test
    @DisplayName("并发: toolCalls / citations / pendingApprovalIds 并发写不丢元素、不抛并发异常")
    void contextCollectionsSurviveConcurrentWrites() throws Exception {
        ToolExecutionContext ctx = newContext();
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        CyclicBarrier barrier = new CyclicBarrier(THREADS);
        List<Future<?>> futures = new ArrayList<>();

        for (int t = 0; t < THREADS; t++) {
            final int thread = t;
            futures.add(pool.submit(() -> {
                barrier.await();
                for (int i = 0; i < PER_THREAD; i++) {
                    String approvalId = "ap-" + thread + "-" + i;
                    ctx.recordToolCall(new ToolExecutionContext.ToolCallRecord(
                            approvalId, "tool-" + thread, "BUILTIN", "{}", "preview", "SUCCESS", null, 1L));
                    ctx.recordCitations(List.of(sampleHit(i)));
                    ctx.addApprovalId(approvalId);
                    ctx.removeApprovalId(approvalId);
                }
                return null;
            }));
        }

        for (Future<?> f : futures) {
            f.get(10, TimeUnit.SECONDS);
        }
        pool.shutdownNow();

        assertEquals(THREADS * PER_THREAD, ctx.getToolCalls().size(), "toolCalls 元素不得因并发写丢失");
        assertEquals(THREADS * PER_THREAD, ctx.getCitations().size(), "citations 元素不得因并发写丢失");
        assertTrue(ctx.getPendingApprovalIds().isEmpty(), "已决议的审批 id 必须被清理");
    }

    @Test
    @DisplayName("并发: 多个 ObservableToolCallback 并行调用共享同一 ctx，调用记录不串不丢")
    void observableCallbacksConcurrentlyRecordToolCalls() throws Exception {
        ToolExecutionContext ctx = newContext();
        ToolLogService toolLogService = mock(ToolLogService.class);

        List<ToolCallback> delegates = new ArrayList<>();
        for (int t = 0; t < THREADS; t++) {
            ToolCallback d = mock(ToolCallback.class);
            when(d.getToolDefinition()).thenReturn(DefaultToolDefinition.builder()
                    .name("tool-" + t).description("d").inputSchema("{}").build());
            when(d.call(anyString())).thenReturn("result-" + t);
            delegates.add(d);
        }

        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        CyclicBarrier barrier = new CyclicBarrier(THREADS);
        List<Future<String>> futures = new ArrayList<>();

        for (int t = 0; t < THREADS; t++) {
            ToolCallback delegate = delegates.get(t);
            ObservableToolCallback cb = new ObservableToolCallback(delegate, "BUILTIN", false,
                    ctx, toolLogService, null);
            futures.add(pool.submit(() -> {
                barrier.await();
                StringBuilder out = new StringBuilder();
                for (int i = 0; i < PER_THREAD / THREADS; i++) {
                    out.append(cb.call("{}"));
                }
                return out.toString();
            }));
        }

        for (Future<String> f : futures) {
            f.get(10, TimeUnit.SECONDS);
        }
        pool.shutdownNow();

        int expectedCalls = THREADS * (PER_THREAD / THREADS);
        assertEquals(expectedCalls, ctx.getToolCalls().size(), "并行工具调用记录不得丢失");
        for (ToolCallback d : delegates) {
            verify(d, times(PER_THREAD / THREADS)).call(anyString());
        }
        assertNull(ToolContextHolder.currentUserId(), "每个工具线程结束后 ThreadLocal 必须清理");
    }
}
