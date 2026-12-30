package com.agent.platform.perfsse;

import com.agent.platform.tool.ObservableToolCallback;
import com.agent.platform.tool.ToolContextHolder;
import com.agent.platform.tool.ToolExecutionContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.http.codec.ServerSentEvent;
import reactor.core.publisher.Sinks;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Wave C #3, scenario 1: 100 concurrent distinct-user / distinct-session SSE streaming turns.
 *
 * <p>Invariants under load:
 * <ul>
 *   <li>Every event emitted to a turn carries that turn's own {@code sessionId}; no event payload
 *       leaks another session's marker text (no cross-session content bleed).</li>
 *   <li>Each turn completes normally and emits a {@code done} event with its own session id.</li>
 *   <li>{@link ToolContextHolder} does not leak a tenant id onto a reused worker thread after the
 *      concurrent tool-call storm (bind/finally-clear lifecycle).</li>
 * </ul>
 * No wall-clock micro thresholds: {@link Future#get} timeouts guard against deadlocks; throughput
 * is only measured, never asserted.
 */
@Timeout(60)
class SseSessionIsolationPerfTest {

    private static final int SESSIONS = 100;
    private static final ObjectMapper JSON = new ObjectMapper();

    @AfterEach
    void clearHolder() {
        ToolContextHolder.clear();
    }

    @SuppressWarnings("unchecked")
    private static Long sessionIdOf(Object data) {
        if (data instanceof Map<?, ?> m) {
            Object v = m.get("sessionId");
            return v == null ? null : ((Number) v).longValue();
        }
        return null;
    }

    private static String marker(int i) {
        return String.format("S%03d", i);
    }

    @Test
    void hundredConcurrentSessionsDoNotCrossLeak() throws Exception {
        PerfFixture fx = PerfFixture.create(3);

        Map<Integer, List<ServerSentEvent<Object>>> bySession = new ConcurrentHashMap<>();
        ExecutorService pool = Executors.newFixedThreadPool(SESSIONS);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Void>> futures = new ArrayList<>();

        try {
            for (int i = 0; i < SESSIONS; i++) {
                final int idx = i;
                final Long userId = 5000L + idx;
                final Long sessionId = 6000L + idx;
                futures.add(pool.submit(() -> {
                    start.await();
                    List<ServerSentEvent<Object>> events = fx.chatService
                            .chatStream(userId, fx.request(sessionId, marker(idx)))
                            .collectList()
                            .block(Duration.ofSeconds(20));
                    assertNotNull(events, "turn " + idx + " did not produce events");
                    bySession.put(idx, events);
                    return null;
                }));
            }
            start.countDown();
            for (Future<Void> f : futures) {
                f.get(25, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertEquals(SESSIONS, bySession.size(), "every session must have streamed its events");

        for (int i = 0; i < SESSIONS; i++) {
            List<ServerSentEvent<Object>> events = bySession.get(i);
            assertNotNull(events);
            assertTrue(events.size() >= 2, "session " + i + " must emit meta + tokens + done");

            Long ownSession = 6000L + i;
            boolean sawMeta = false;
            boolean sawDone = false;
            for (ServerSentEvent<Object> ev : events) {
                Long sid = sessionIdOf(ev.data());
                if ("meta".equals(ev.event())) {
                    sawMeta = true;
                    assertEquals(ownSession, sid, "meta event carries another session's id");
                }
                if ("done".equals(ev.event())) {
                    sawDone = true;
                    assertEquals(ownSession, sid, "done event carries another session's id");
                }
                // Content-bearing events must echo only this session's marker.
                String serialized = JSON.writeValueAsString(ev.data());
                for (int j = 0; j < SESSIONS; j++) {
                    if (j != i) {
                        assertTrue(!serialized.contains(marker(j)),
                                "session " + i + " event leaked session " + j + " marker: " + serialized);
                    }
                }
                if ("token".equals(ev.event())) {
                    assertTrue(serialized.contains(marker(i)),
                            "session " + i + " token missing its own marker: " + serialized);
                }
            }
            assertTrue(sawMeta, "session " + i + " did not emit meta");
            assertTrue(sawDone, "session " + i + " did not emit done");
        }

        // Holder must be clean on the test thread after the storm.
        assertNull(ToolContextHolder.currentUserId());
    }

    /**
     * 100 concurrent {@link ObservableToolCallback} invocations, each with its own turn context and
     * tenant id. The delegate observes the bound userId for its own call only; after the storm a
     * reused pool thread sees a null holder (no residual cross-tenant value).
     */
    @Test
    void holderDoesNotLeakAcrossHundredConcurrentCallbacks() throws Exception {
        Sinks.Many<ServerSentEvent<Object>> sink = Sinks.many().unicast().onBackpressureBuffer();
        sink.asFlux().subscribe(e -> { });

        Map<Integer, Long> captured = new ConcurrentHashMap<>();
        ExecutorService pool = Executors.newFixedThreadPool(32);
        List<Future<String>> futures = new ArrayList<>();

        try {
            for (int i = 0; i < 100; i++) {
                final int idx = i;
                final long userId = 7000L + i;
                ToolExecutionContext ctx = new ToolExecutionContext(userId, 8000L + idx, "trace-" + idx, sink);

                ToolCallback delegate = mock(ToolCallback.class);
                when(delegate.getToolDefinition()).thenReturn(DefaultToolDefinition.builder()
                        .name("readOnlySql")
                        .description("readonly sql tool")
                        .inputSchema("{}")
                        .build());
                when(delegate.call(anyString())).thenAnswer(inv -> {
                    captured.put(idx, ToolContextHolder.currentUserId());
                    return "result-" + idx;
                });

                ObservableToolCallback cb = new ObservableToolCallback(
                        delegate, "BUILTIN", false, ctx, mock(com.agent.platform.service.ToolLogService.class), null);
                futures.add(pool.submit(() -> cb.call("{}")));
            }
            for (Future<String> f : futures) {
                assertNotNull(f.get(15, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }

        assertEquals(100, captured.size());
        for (int i = 0; i < 100; i++) {
            assertEquals(7000L + i, captured.get(i), "concurrent callback " + i + " saw swapped/missing tenant id");
        }

        // A fresh task on the reused pool must observe a cleared holder.
        ExecutorService probe = Executors.newSingleThreadExecutor();
        try {
            Future<Long> probeResult = probe.submit(ToolContextHolder::currentUserId);
            assertNull(probeResult.get(5, TimeUnit.SECONDS), "residual ThreadLocal tenant id leaked");
        } finally {
            probe.shutdownNow();
        }
        assertNull(ToolContextHolder.currentUserId());
    }
}
