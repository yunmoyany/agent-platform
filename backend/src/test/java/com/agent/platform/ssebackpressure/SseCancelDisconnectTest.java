package com.agent.platform.ssebackpressure;

import com.agent.platform.service.SessionTurnLockRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.http.codec.ServerSentEvent;
import org.reactivestreams.Subscription;
import reactor.core.Disposable;
import reactor.core.publisher.BaseSubscriber;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static com.agent.platform.ssebackpressure.SseSupport.awaitUntil;
import static com.agent.platform.ssebackpressure.SseSupport.countEvents;
import static com.agent.platform.ssebackpressure.SseSupport.errorCode;
import static com.agent.platform.ssebackpressure.SseSupport.eventName;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Deterministic cancel / disconnect propagation for the SSE streaming path.
 *
 * <p>Invariants:
 * <ul>
 *   <li>When the client disconnects mid-stream, the upstream model subscription is disposed
 *       (no further upstream demand / token production).</li>
 *   <li>The turn lock is released on the cancel path; a later turn on the same session is not
 *       permanently deadlocked and is not rejected with {@code 4090}.</li>
 *   <li>A cancelled stream never emits a terminal {@code done} or {@code error} after the disconnect.</li>
 * </ul>
 * All waits use bounded latches / condition polling; no fixed wall-clock sleep to guess timing.
 */
@Timeout(30)
class SseCancelDisconnectTest {

    @Test
    void cancelMidFlightDisposesUpstreamAndReleasesLock() throws Exception {
        SseFixture fx = SseFixture.create(500);
        Long userId = 1L;
        Long sessionId = 77L;

        CollectingSubscriber subscriber = new CollectingSubscriber();
        fx.chatService.chatStream(userId, fx.request(sessionId, "cancel me"))
                .subscribeWith(subscriber);
        Disposable disposable = subscriber;

        assertTrue(fx.model.awaitFirstChunk(5_000), "model did not emit its first chunk");

        // Client disconnects while the stream is still in flight.
        disposable.dispose();

        // Upstream subscription must be disposed; poll instead of sleeping on a fragile clock.
        assertTrue(awaitUntil(() -> fx.model.activeSubscriptions() == 0, 3_000),
                "upstream model stream was not disposed after cancel");
        assertTrue(fx.model.cancelSignals() >= 1, "downstream cancel signal did not reach the model flux");
        assertTrue(fx.model.disposeSignals() >= 1, "model flux doFinally disposal did not run");

        // Turn lock must be released on the cancel path.
        assertTrue(awaitUntil(() -> !fx.lockRegistry.isActive(userId, sessionId), 3_000),
                "turn lock was not released after cancel");
        assertFalse(fx.lockRegistry.isActive(userId, sessionId), "turn lock leaked after cancel");

        List<ServerSentEvent<Object>> cancelledEvents = subscriber.snapshot();
        // A cancelled stream must not finish with done/error; it stops mid-flight only.
        assertEquals(0, countEvents(cancelledEvents, "done"), "cancelled stream emitted done");
        assertEquals(0, countEvents(cancelledEvents, "error"), "cancelled stream emitted error");
        assertTrue(countEvents(cancelledEvents, "token") < 500,
                "cancelled stream received every chunk although it was disconnected early");
    }

    @Test
    void followUpTurnOnSameSessionIsNotDeadlockedAfterCancel() throws Exception {
        SseFixture fx = SseFixture.create(50);
        Long userId = 2L;
        Long sessionId = 88L;

        CollectingSubscriber first = new CollectingSubscriber();
        fx.chatService.chatStream(userId, fx.request(sessionId, "first"))
                .subscribeWith(first);
        Disposable disposable = first;
        assertTrue(fx.model.awaitFirstChunk(5_000));
        disposable.dispose();

        assertTrue(awaitUntil(() -> fx.model.activeSubscriptions() == 0, 3_000));
        assertTrue(awaitUntil(() -> !fx.lockRegistry.isActive(userId, sessionId), 3_000));

        // Immediately start a new turn on the SAME session: it must proceed normally, not be
        // rejected as "turn in progress" (4090).
        List<ServerSentEvent<Object>> followUp = fx.chatService.chatStream(userId, fx.request(sessionId, "second"))
                .collectList()
                .block(Duration.ofSeconds(10));
        assertNotNull(followUp);
        assertTrue(followUp.stream().anyMatch(e -> "done".equals(eventName(e))),
                "follow-up turn did not complete");
        assertFalse(followUp.stream().anyMatch(e ->
                Long.valueOf(SessionTurnLockRegistry.TURN_IN_PROGRESS_CODE).equals(errorCode(e))),
                "follow-up turn was rejected with turn-in-progress after the previous cancel");
    }

    /** Collects SSE events thread-safely; requests demand one at a time. */
    private static final class CollectingSubscriber
            extends BaseSubscriber<ServerSentEvent<Object>> {

        private final List<ServerSentEvent<Object>> events = Collections.synchronizedList(new ArrayList<>());
        private final CountDownLatch subscribed = new CountDownLatch(1);

        @Override
        protected void hookOnSubscribe(Subscription subscription) {
            subscribed.countDown();
            request(1);
        }

        @Override
        protected void hookOnNext(ServerSentEvent<Object> event) {
            events.add(event);
            request(1);
        }

        List<ServerSentEvent<Object>> snapshot() {
            synchronized (events) {
                return new ArrayList<>(events);
            }
        }

        @SuppressWarnings("unused")
        boolean awaitSubscribed(long timeoutMillis) throws InterruptedException {
            return subscribed.await(timeoutMillis, TimeUnit.MILLISECONDS);
        }
    }
}
