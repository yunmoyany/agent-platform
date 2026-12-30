package com.agent.platform.perfsse;

import com.agent.platform.service.SessionTurnLockRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.http.codec.ServerSentEvent;
import reactor.core.Disposable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * Wave C #3, scenario 2: same-session reentry guard under concurrency, plus a cancel / disconnect
 * storm over 50 slow streaming turns.
 *
 * <p>Contracts verified against the production code (ChatService + SessionTurnLockRegistry):
 * <ul>
 *   <li>A second concurrent turn on the same user+session is rejected fast with error code
 *       {@code 4090} and never reaches the model or history persistence.</li>
 *   <li>After a turn is cancelled mid-flight (client disconnect), the turn lock is released and
 *       the upstream subscription is disposed; a later turn on the session is not deadlocked.</li>
 * </ul>
 * No wall-clock micro thresholds: future timeouts guard against deadlocks.
 */
@Timeout(60)
class SameSessionReentryCancelPerfTest {

    @SuppressWarnings("unchecked")
    private static Long codeOf(ServerSentEvent<Object> ev) {
        Object data = ev.data();
        if (data instanceof Map<?, ?> m) {
            Object v = m.get("code");
            return v == null ? null : ((Number) v).longValue();
        }
        return null;
    }

    @Test
    void concurrentReentryOnSameSessionIsRejectedFast() throws Exception {
        PerfFixture fx = PerfFixture.create(1);
        Long userId = 42L;
        Long sessionId = 100L;

        // Simulate an in-flight first turn holding the turn lock (the lock it owns is released by
        // that turn's doFinally, exactly as ChatService does on completion).
        assertTrue(fx.lockRegistry.tryAcquire(userId, sessionId));

        int threads = 20;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<List<ServerSentEvent<Object>>>> futures = new ArrayList<>();

        try {
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return fx.chatService.chatStream(userId, fx.request(sessionId, "reentry-" + Thread.currentThread().getId()))
                            .collectList()
                            .block(Duration.ofSeconds(10));
                }));
            }
            start.countDown();

            for (Future<List<ServerSentEvent<Object>>> f : futures) {
                List<ServerSentEvent<Object>> events = f.get(15, TimeUnit.SECONDS);
                assertNotNull(events);
                assertEquals(1, events.size(), "rejected turn must surface exactly one error event");
                assertEquals("error", events.get(0).event());
                assertEquals(SessionTurnLockRegistry.TURN_IN_PROGRESS_CODE, codeOf(events.get(0)));
            }
        } finally {
            pool.shutdownNow();
        }

        // Rejected turns must not persist a user message or touch the LLM.
        verify(fx.historyService, never()).appendUserMessage(any(), any(), any(), any(), any());
        verify(fx.chatModelFactory, never()).createChatClient(any(), any(), any());

        // After the first turn releases its lock, a fresh turn on the same session proceeds normally.
        fx.lockRegistry.release(userId, sessionId);
        List<ServerSentEvent<Object>> afterRelease = fx.chatService.chatStream(userId, fx.request(sessionId, "after-release"))
                .collectList()
                .block(Duration.ofSeconds(20));
        assertNotNull(afterRelease);
        assertTrue(afterRelease.stream().anyMatch(e -> "done".equals(e.event())));
    }

    @Test
    void cancelStormReleasesUpstreamAndLocksWithoutDeadlock() throws Exception {
        // Generous hold duration so streams stay open until all 50 have subscribed, even under heavy CI load.
        PerfFixture fx = PerfFixture.create(1, 15_000);

        int streams = 50;
        ExecutorService pool = Executors.newFixedThreadPool(streams);
        List<Disposable> disposables = Collections.synchronizedList(new ArrayList<>());

        try {
            for (int i = 0; i < streams; i++) {
                final long sessionId = 3000L + i;
                List<ServerSentEvent<Object>> events = Collections.synchronizedList(new ArrayList<>());
                Disposable d = fx.chatService.chatStream(99L, fx.request(sessionId, "cancel-me-" + i))
                        .subscribe(events::add);
                disposables.add(d);
            }

            // Deterministically wait until all 50 streams are subscribed mid-flight (bounded poll, no fixed sleep race).
            long readyDeadline = System.currentTimeMillis() + 10_000;
            while (fx.model.activeSubscriptions() < streams && System.currentTimeMillis() < readyDeadline) {
                Thread.sleep(20);
            }
            assertTrue(fx.model.activeSubscriptions() >= streams - 1,
                    "most streams should be active before cancel, active=" + fx.model.activeSubscriptions());

            // Simulate 50 clients disconnecting mid-flight.
            disposables.forEach(Disposable::dispose);

            // Upstream subscriptions must be released; poll instead of sleeping on a fragile clock.
            long deadline = System.currentTimeMillis() + 10_000;
            while (fx.model.activeSubscriptions() > 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            assertEquals(0, fx.model.activeSubscriptions(), "upstream streams were not disposed after cancel");

            for (long sessionId = 3000L; sessionId < 3000L + streams; sessionId++) {
                assertFalse(fx.lockRegistry.isActive(99L, sessionId),
                        "turn lock must be released after cancel, session=" + sessionId);
            }
        } finally {
            pool.shutdownNow();
        }

        // A later turn on a fresh session must not be blocked by any leaked lock.
        List<ServerSentEvent<Object>> followUp = fx.chatService.chatStream(99L, fx.request(9000L, "follow-up"))
                .collectList()
                .block(Duration.ofSeconds(20));
        assertNotNull(followUp);
        assertTrue(followUp.stream().anyMatch(e -> "done".equals(e.event())));
    }
}
