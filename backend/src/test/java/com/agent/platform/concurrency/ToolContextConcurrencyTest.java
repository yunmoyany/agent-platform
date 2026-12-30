package com.agent.platform.concurrency;

import com.agent.platform.service.HybridSearchFusion;
import com.agent.platform.service.ToolLogService;
import com.agent.platform.tool.ObservableToolCallback;
import com.agent.platform.tool.ToolContextHolder;
import com.agent.platform.tool.ToolExecutionContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.http.codec.ServerSentEvent;
import reactor.core.publisher.Sinks;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Concurrency correctness tests for the per-turn {@link ToolExecutionContext} shared collections
 * and the {@link ToolContextHolder} ThreadLocal used to propagate tenant identity into tool
 * callbacks.
 *
 * <p>Goals:
 * <ul>
 *   <li>Writers and readers racing on the context's tool-call / citation / approval-id collections
 *       must not throw {@link java.util.ConcurrentModificationException}; every record must be
 *       retained intact.</li>
 *   <li>On a reused fixed-size thread pool, a task that binds a userId and clears it in
 *       {@code finally} must not leak its value into the next task reusing that thread.</li>
 *   <li>Through {@link ObservableToolCallback}, concurrent per-turn calls must bind the correct
 *       per-call userId onto the executing thread.</li>
 * </ul>
 */
@Timeout(30)
class ToolContextConcurrencyTest {

    private static final int WRITER_THREADS = 16;
    private static final int READER_THREADS = 8;
    private static final int RECORDS_PER_WRITER = 20;
    private static final int POOL_REUSE_THREADS = 32;
    private static final int REUSE_ROUNDS = 25;

    @AfterEach
    void clearHolder() {
        ToolContextHolder.clear();
    }

    private ToolExecutionContext newContext(long userId, String traceId, Sinks.Many<ServerSentEvent<Object>> sink) {
        return new ToolExecutionContext(userId, userId, traceId, sink);
    }

    /**
     * 16 writer threads concurrently append tool-call records, citations and approval ids, while
     * 8 reader threads repeatedly iterate the same collections. Assert no CME escapes and the
     * final counts are complete (no lost/duplicated records).
     */
    @Test
    void sharedContextCollectionsSurviveConcurrentWritesAndIteration() throws Exception {
        Sinks.Many<ServerSentEvent<Object>> sink = Sinks.many().unicast().onBackpressureBuffer();
        sink.asFlux().subscribe(e -> { });
        ToolExecutionContext ctx = newContext(1001L, "trace-concurrency", sink);

        List<HybridSearchFusion.FusedHit> hitsPerWriter = new ArrayList<>();
        for (int i = 0; i < RECORDS_PER_WRITER; i++) {
            hitsPerWriter.add(new HybridSearchFusion.FusedHit(
                    (long) i, 1L, "doc-" + i + ".md", i, "chunk content " + i,
                    0.5 + i * 0.01, 0.01, "vector"));
        }

        AtomicInteger cmeCount = new AtomicInteger(0);
        int totalThreads = WRITER_THREADS + READER_THREADS;
        CyclicBarrier barrier = new CyclicBarrier(totalThreads);
        ExecutorService pool = Executors.newFixedThreadPool(totalThreads);
        List<Future<Void>> futures = new ArrayList<>();

        try {
            // Writers
            for (int w = 0; w < WRITER_THREADS; w++) {
                final int writerId = w;
                futures.add(pool.submit(() -> {
                    barrier.await();
                    try {
                        for (int k = 0; k < RECORDS_PER_WRITER; k++) {
                            ctx.recordToolCall(new ToolExecutionContext.ToolCallRecord(
                                    "call-" + writerId + "-" + k, "tool-" + writerId, "BUILTIN",
                                    "{}", "preview", "SUCCESS", null, 12L));
                        }
                        ctx.recordCitations(hitsPerWriter);
                        for (int k = 0; k < 10; k++) {
                            String approvalId = "ap-" + writerId + "-" + k;
                            ctx.addApprovalId(approvalId);
                            ctx.removeApprovalId(approvalId);
                        }
                    } catch (java.util.ConcurrentModificationException cme) {
                        cmeCount.incrementAndGet();
                    }
                    return null;
                }));
            }

            // Readers: repeatedly iterate and snapshot sizes, watching for CME.
            for (int r = 0; r < READER_THREADS; r++) {
                futures.add(pool.submit(() -> {
                    barrier.await();
                    try {
                        for (int loop = 0; loop < 200; loop++) {
                            for (ToolExecutionContext.ToolCallRecord rec : ctx.getToolCalls()) {
                                assertNotNull(rec.getCallId());
                            }
                            for (HybridSearchFusion.FusedHit hit : ctx.getCitations()) {
                                assertNotNull(hit.getDocId());
                            }
                            Set<String> pending = ctx.getPendingApprovalIds();
                            for (String id : pending) {
                                assertNotNull(id);
                            }
                            assertTrue(ctx.getToolCalls().size() >= 0);
                            assertTrue(ctx.getCitations().size() >= 0);
                        }
                    } catch (java.util.ConcurrentModificationException cme) {
                        cmeCount.incrementAndGet();
                    }
                    return null;
                }));
            }

            for (Future<Void> f : futures) {
                f.get(10, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertEquals(0, cmeCount.get(), "no ConcurrentModificationException may escape");
        assertEquals(WRITER_THREADS * RECORDS_PER_WRITER, ctx.getToolCalls().size(),
                "tool-call records must all be retained");
        assertEquals(WRITER_THREADS * RECORDS_PER_WRITER, ctx.getCitations().size(),
                "citations must all be retained");
        assertTrue(ctx.getPendingApprovalIds().isEmpty(),
                "approval ids added then removed must leave the pending set empty");
    }

    /**
     * On a 32-thread fixed pool, tasks follow the production bind/finally-clear lifecycle:
     * bind userId 1001, read it back inside the task, clear in {@code finally}. The next task
     * reusing the same thread must observe a null ThreadLocal (no residual cross-talk).
     */
    @Test
    void threadLocalUserIdDoesNotLeakAcrossPoolReuse() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(POOL_REUSE_THREADS);
        List<Future<Void>> futures = new ArrayList<>();

        try {
            for (int round = 0; round < REUSE_ROUNDS; round++) {
                // Task A: proper try/finally lifecycle (mirrors ObservableToolCallback.call).
                Future<Void> a = pool.submit(() -> {
                    ToolContextHolder.bind(1001L);
                    try {
                        assertEquals(1001L, ToolContextHolder.currentUserId(),
                                "bound userId must be visible inside the task");
                    } finally {
                        ToolContextHolder.clear();
                    }
                    return null;
                });
                a.get(10, TimeUnit.SECONDS);

                // Task B: may land on the same reused thread; must see no residual value.
                Future<Void> b = pool.submit(() -> {
                    assertNull(ToolContextHolder.currentUserId(),
                            "residual ThreadLocal value leaked from a previous task");
                    return null;
                });
                futures.add(b);
            }
            for (Future<Void> f : futures) {
                f.get(10, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        assertNull(ToolContextHolder.currentUserId());
    }

    /**
     * 16 concurrent callback invocations, each with its own turn context and userId. The
     * delegate must observe the userId bound by the wrapper on its executing thread; values
     * must not be swapped between concurrent calls.
     */
    @Test
    void observableCallbackBindsPerCallUserIdUnderConcurrency() throws Exception {
        Sinks.Many<ServerSentEvent<Object>> sink = Sinks.many().unicast().onBackpressureBuffer();
        sink.asFlux().subscribe(e -> { });

        Map<Integer, Long> capturedByCall = new ConcurrentHashMap<>();
        ExecutorService pool = Executors.newFixedThreadPool(WRITER_THREADS);
        List<Future<String>> futures = new ArrayList<>();

        try {
            for (int i = 0; i < WRITER_THREADS; i++) {
                final int callIndex = i;
                final long userId = 1001L + i;
                ToolExecutionContext ctx = newContext(userId, "trace-" + callIndex, sink);

                ToolCallback delegate = mock(ToolCallback.class);
                when(delegate.getToolDefinition()).thenReturn(DefaultToolDefinition.builder()
                        .name("readOnlySql")
                        .description("readonly sql tool")
                        .inputSchema("{}")
                        .build());
                when(delegate.call(anyString())).thenAnswer(inv -> {
                    capturedByCall.put(callIndex, ToolContextHolder.currentUserId());
                    return "result-" + callIndex;
                });

                ObservableToolCallback cb = new ObservableToolCallback(
                        delegate, "BUILTIN", false, ctx, mock(ToolLogService.class), null);

                futures.add(pool.submit(() -> cb.call("{}")));
            }

            for (Future<String> f : futures) {
                assertNotNull(f.get(10, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }

        assertEquals(WRITER_THREADS, capturedByCall.size());
        for (int i = 0; i < WRITER_THREADS; i++) {
            assertEquals(1001L + i, capturedByCall.get(i),
                    "userId for concurrent call " + i + " was swapped or missing");
        }
        assertNull(ToolContextHolder.currentUserId(), "main thread holder must remain clean");
    }
}
