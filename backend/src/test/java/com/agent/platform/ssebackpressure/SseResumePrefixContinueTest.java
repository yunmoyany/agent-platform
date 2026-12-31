package com.agent.platform.ssebackpressure;

import com.agent.platform.service.ChatService;
import com.agent.platform.service.SessionTurnLockRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.reactivestreams.Subscription;
import org.springframework.http.codec.ServerSentEvent;
import reactor.core.publisher.BaseSubscriber;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static com.agent.platform.ssebackpressure.SseSupport.awaitUntil;
import static com.agent.platform.ssebackpressure.SseSupport.countEvents;
import static com.agent.platform.ssebackpressure.SseSupport.dataMap;
import static com.agent.platform.ssebackpressure.SseSupport.errorCode;
import static com.agent.platform.ssebackpressure.SseSupport.eventName;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P2 PREFIX_CONTINUE contract tests: a SUSPENDED stream (grace expired / process restart) is
 * claimed via lease CAS, the persisted token prefix is rebuilt and the model semantically
 * continues to a single {@code done}; unrecoverable interruption points degrade to 4091.
 */
@Timeout(30)
class SseResumePrefixContinueTest {

    @Test
    void suspendedStreamIsClaimedContinuesPrefixAndFinishesResumed() throws Exception {
        SseFixture fx = SseFixture.createResumable(4, 150, true);
        Long userId = 11L;
        Long sessionId = 80L;

        CollectingSubscriber first = new CollectingSubscriber();
        fx.chatService.chatStream(userId, fx.request(sessionId, "prefix")).subscribeWith(first);
        assertTrue(fx.model.awaitFirstChunk(5_000));
        String key = awaitCheckpointKey(first);
        first.dispose();
        assertTrue(awaitUntil(() -> "SUSPENDED".equals(fx.fakeStream.stateOf(key)), 5_000),
                "grace expiry must suspend the stream first");

        // The partial answer was persisted by the grace-expiry path; the continuation must complete
        // that row in place instead of appending a duplicate assistant message.
        fx.model.releaseGate();

        CollectingSubscriber resumed = new CollectingSubscriber();
        fx.chatService.resumeStream(userId, key, 0).subscribeWith(resumed);
        assertTrue(resumed.awaitTerminal(10_000), "prefix-continue stream did not terminate");

        List<ServerSentEvent<Object>> events = resumed.snapshot();
        assertEquals("meta", eventName(events.get(0)));
        assertEquals("resume", eventName(events.get(1)));
        Map<String, Object> meta = dataMap(events.get(0));
        assertEquals(Boolean.TRUE, meta.get("resumed"));
        assertEquals(key, meta.get("checkpointKey"));
        assertEquals("PREFIX_CONTINUE", dataMap(events.get(1)).get("mode"));

        assertEquals(1, countEvents(events, "done"), "exactly one done event");
        assertEquals("done", eventName(events.get(events.size() - 1)));
        Map<String, Object> done = dataMap(events.get(events.size() - 1));
        assertEquals(Boolean.TRUE, done.get("resumed"));

        List<Integer> ids = events.stream().map(SseResumePrefixContinueTest::idOf).filter(i -> i > 0).toList();
        assertTrue(ids.size() >= 6, "replayed prefix + 4 continuation tokens + done expected: " + ids);
        for (int i = 1; i < ids.size(); i++) {
            assertTrue(ids.get(i) > ids.get(i - 1), "seq ids must be strictly increasing: " + ids);
        }

        assertTrue(awaitUntil(() -> "RESUMED".equals(fx.fakeStream.stateOf(key)), 3_000));
        assertEquals("PREFIX_CONTINUE", resumeModeOf(fx, key));
        assertTrue(awaitUntil(() -> !fx.lockRegistry.isActive(userId, sessionId), 3_000),
                "turn lock must be released when the continuation finishes");
        long doneInLog = fx.fakeStream.eventsOf(key).stream().filter(e -> "done".equals(e.getEvent())).count();
        assertEquals(1, doneInLog, "exactly one done persisted in the event log");
        verify(fx.historyService, times(1)).replaceAssistantMessage(eq(userId), eq(2L),
                contains("token#0"), isNull(), isNull(), anyInt(), anyInt(), anyLong());
    }

    @Test
    void degradeWithErrorCode4091WhenToolCallInterrupted() {
        SseFixture fx = SseFixture.createResumable(2, 5_000, false);
        Long userId = 12L;
        String key = fx.fakeStream.openStream(userId, 81L, 10L, "trace-tool", 1L);
        fx.fakeStream.appendEvent(key, "meta", Map.of("sessionId", 81L));
        fx.fakeStream.appendEvent(key, "tool_start", Map.of("callId", "c1", "toolName", "calculate"));
        fx.fakeStream.finishStream(key, "SUSPENDED", "client disconnected");

        List<ServerSentEvent<Object>> out = fx.chatService.resumeStream(userId, key, 0)
                .collectList().block(Duration.ofSeconds(10));
        assertNotNull(out);
        assertEquals(1, out.size());
        assertEquals("error", eventName(out.get(0)));
        assertEquals((long) ChatService.RESUME_UNAVAILABLE_CODE, errorCode(out.get(0)));
        assertEquals("RESUME_FAILED", fx.fakeStream.stateOf(key));
    }

    @Test
    void degradeWhenNoAssistantPrefixExists() {
        SseFixture fx = SseFixture.createResumable(2, 5_000, false);
        Long userId = 13L;
        String key = fx.fakeStream.openStream(userId, 82L, 10L, "trace-empty", 1L);
        fx.fakeStream.appendEvent(key, "meta", Map.of("sessionId", 82L));
        fx.fakeStream.finishStream(key, "SUSPENDED", "client disconnected");

        List<ServerSentEvent<Object>> out = fx.chatService.resumeStream(userId, key, 0)
                .collectList().block(Duration.ofSeconds(10));
        assertNotNull(out);
        assertEquals(1, out.size());
        assertEquals("error", eventName(out.get(0)));
        assertEquals((long) ChatService.RESUME_UNAVAILABLE_CODE, errorCode(out.get(0)));
        assertEquals("RESUME_FAILED", fx.fakeStream.stateOf(key));
    }

    @Test
    void turnLockContentionRevertsClaimAndReturns4090() throws Exception {
        SseFixture fx = SseFixture.createResumable(4, 150, true);
        Long userId = 14L;
        Long sessionId = 83L;

        CollectingSubscriber first = new CollectingSubscriber();
        fx.chatService.chatStream(userId, fx.request(sessionId, "contend")).subscribeWith(first);
        assertTrue(fx.model.awaitFirstChunk(5_000));
        String key = awaitCheckpointKey(first);
        first.dispose();
        assertTrue(awaitUntil(() -> "SUSPENDED".equals(fx.fakeStream.stateOf(key)), 5_000));
        fx.model.releaseGate();

        // A brand-new turn on the same session holds the lock: resume must back off with 4090
        // and give the claim back so a later resume can retry.
        assertTrue(fx.lockRegistry.tryAcquire(userId, sessionId));
        try {
            List<ServerSentEvent<Object>> out = fx.chatService.resumeStream(userId, key, 0)
                    .collectList().block(Duration.ofSeconds(10));
            assertNotNull(out);
            assertEquals(1, out.size());
            assertEquals("error", eventName(out.get(0)));
            assertEquals((long) SessionTurnLockRegistry.TURN_IN_PROGRESS_CODE, errorCode(out.get(0)));
            assertEquals("SUSPENDED", fx.fakeStream.stateOf(key), "claim must be reverted to SUSPENDED");
        } finally {
            fx.lockRegistry.release(userId, sessionId);
        }
    }

    @Test
    void replayOnlyCompletesWhenDoneAlreadyPersistedBeforeCrash() {
        SseFixture fx = SseFixture.createResumable(2, 5_000, false);
        Long userId = 15L;
        String key = fx.fakeStream.openStream(userId, 84L, 10L, "trace-done", 1L);
        fx.fakeStream.appendEvent(key, "meta", Map.of("sessionId", 84L));
        fx.fakeStream.appendEvent(key, "token", Map.of("content", "partial"));
        fx.fakeStream.appendEvent(key, "done", Map.of("sessionId", 84L));
        fx.fakeStream.finishStream(key, "SUSPENDED", "crashed before finish");

        List<ServerSentEvent<Object>> out = fx.chatService.resumeStream(userId, key, 0)
                .collectList().block(Duration.ofSeconds(10));
        assertNotNull(out);
        assertEquals("meta", eventName(out.get(0)));
        assertEquals(Boolean.TRUE, dataMap(out.get(0)).get("replayOnly"));
        assertEquals(1, countEvents(out, "done"), "persisted done replayed exactly once");
        assertEquals("done", eventName(out.get(out.size() - 1)));
        assertEquals("RESUMED", fx.fakeStream.stateOf(key));
    }

    private static String resumeModeOf(SseFixture fx, String key) {
        return fx.fakeStream.listOwned(11L, 10).stream()
                .filter(r -> key.equals(r.getCheckpointKey()))
                .findFirst()
                .map(r -> r.getResumeMode() == null ? "" : r.getResumeMode())
                .orElse("");
    }

    private static String awaitCheckpointKey(CollectingSubscriber sub) {
        assertTrue(awaitUntil(() -> sub.snapshot().stream().anyMatch(e -> {
            Object k = dataMap(e).get("checkpointKey");
            return k != null && String.valueOf(k).startsWith("chk_");
        }), 5_000), "meta event with checkpointKey was not received");
        return sub.snapshot().stream()
                .map(SseSupport::dataMap)
                .map(m -> m.get("checkpointKey"))
                .filter(java.util.Objects::nonNull)
                .map(String::valueOf)
                .filter(k -> k.startsWith("chk_"))
                .findFirst()
                .orElseThrow();
    }

    private static int idOf(ServerSentEvent<Object> ev) {
        if (ev == null || ev.id() == null) return -1;
        try {
            return Integer.parseInt(ev.id());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static final class CollectingSubscriber extends BaseSubscriber<ServerSentEvent<Object>> {

        private final List<ServerSentEvent<Object>> events = Collections.synchronizedList(new ArrayList<>());
        private final CountDownLatch terminal = new CountDownLatch(1);

        @Override
        protected void hookOnSubscribe(Subscription subscription) {
            request(1);
        }

        @Override
        protected void hookOnNext(ServerSentEvent<Object> event) {
            events.add(event);
            request(1);
        }

        @Override
        protected void hookOnComplete() {
            terminal.countDown();
        }

        @Override
        protected void hookOnError(Throwable throwable) {
            terminal.countDown();
        }

        List<ServerSentEvent<Object>> snapshot() {
            synchronized (events) {
                return new ArrayList<>(events);
            }
        }

        boolean awaitTerminal(long timeoutMillis) throws InterruptedException {
            return terminal.await(timeoutMillis, TimeUnit.MILLISECONDS);
        }
    }
}
