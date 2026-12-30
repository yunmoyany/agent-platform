package com.agent.platform.ssebackpressure;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.http.codec.ServerSentEvent;
import org.reactivestreams.Subscription;
import reactor.core.publisher.BaseSubscriber;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static com.agent.platform.ssebackpressure.SseSupport.eventName;
import static com.agent.platform.ssebackpressure.SseSupport.tokenContent;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Reactor backpressure / ordering behaviour of the SSE pipeline.
 *
 * <p>The production sink is {@code Sinks.many().unicast().onBackpressureBuffer()} (see ChatService
 * assembly): an <em>unbounded</em> in-memory buffer. These tests verify the currently observable
 * contract: a slow consumer pulling one demand at a time still receives chunks in strict order, and
 * a controlled bulk burst (5000 small chunks) is delivered completely without a Reactor overflow /
 * onErrorDropped. The unbounded-buffer risk itself is documented in the wave report; these tests do
 * not assert wall-clock queue sizes.
 */
@Timeout(30)
class SseBackpressureOrderTest {

    @Test
    void slowConsumerPullingOneAtATimeKeepsStrictOrder() throws Exception {
        int chunks = 300;
        SseFixture fx = SseFixture.create(chunks);

        ManualDemandSubscriber subscriber = new ManualDemandSubscriber();
        fx.chatService.chatStream(21L, fx.request(61L, "slow consumer")).subscribe(subscriber);
        assertTrue(subscriber.done.await(10, TimeUnit.SECONDS), "stream did not complete");
        assertNull(subscriber.error.get(), "unexpected stream error");

        List<Integer> indices = subscriber.tokenIndices();
        assertEquals(chunks, indices.size(), "all chunks must reach the slow consumer");
        for (int i = 0; i < chunks; i++) {
            assertEquals(i, indices.get(i), "chunk out of order at position " + i);
        }
    }

    @Test
    void controlledBulkBurstDeliveredInOrderWithoutOverflow() throws Exception {
        int chunks = 5_000;
        SseFixture fx = SseFixture.create(chunks);

        ManualDemandSubscriber subscriber = new ManualDemandSubscriber(Long.MAX_VALUE);
        fx.chatService.chatStream(22L, fx.request(62L, "bulk burst")).subscribe(subscriber);
        assertTrue(subscriber.done.await(15, TimeUnit.SECONDS), "bulk stream did not complete");
        assertNull(subscriber.error.get(), "unexpected stream error / dropped overflow");

        List<Integer> indices = subscriber.tokenIndices();
        assertEquals(chunks, indices.size(), "all bulk chunks must be delivered");
        for (int i = 0; i < chunks; i++) {
            assertEquals(i, indices.get(i), "bulk chunk out of order at position " + i);
        }
    }

    /** Subscriber that records token chunk indices and signals completion / error. */
    private static final class ManualDemandSubscriber
            extends BaseSubscriber<ServerSentEvent<Object>> {

        private final long initialRequest;
        private final List<ServerSentEvent<Object>> events = Collections.synchronizedList(new ArrayList<>());
        private final CountDownLatch done = new CountDownLatch(1);
        private final AtomicReference<Throwable> error = new AtomicReference<>();

        ManualDemandSubscriber() {
            this(1);
        }

        ManualDemandSubscriber(long initialRequest) {
            this.initialRequest = initialRequest;
        }

        @Override
        protected void hookOnSubscribe(Subscription subscription) {
            request(initialRequest);
        }

        @Override
        protected void hookOnNext(ServerSentEvent<Object> event) {
            events.add(event);
            if (initialRequest == 1) {
                request(1);
            }
        }

        @Override
        protected void hookOnComplete() {
            done.countDown();
        }

        @Override
        protected void hookOnError(Throwable throwable) {
            error.set(throwable);
            done.countDown();
        }

        List<Integer> tokenIndices() {
            List<Integer> indices = new ArrayList<>();
            synchronized (events) {
                for (ServerSentEvent<Object> ev : events) {
                    if ("token".equals(eventName(ev))) {
                        String content = tokenContent(ev);
                        indices.add(Integer.parseInt(content.substring(content.indexOf('#') + 1)));
                    }
                }
            }
            return indices;
        }
    }
}
