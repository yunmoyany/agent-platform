package com.agent.platform.ssebackpressure;

import com.agent.platform.entity.AiCheckpointEvent;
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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P1 resumable stream contract tests (same-process disconnect grace + live reconnect + explicit
 * stop + replay-only fallback).
 */
@Timeout(30)
class SseResumeTest {

    @Test
    void disconnectWithinGraceKeepsUpstreamAliveAndCompletesInBackground() throws Exception {
        SseFixture fx = SseFixture.createResumable(5, 2_000, true);
        Long userId = 1L;
        Long sessionId = 70L;

        CollectingSubscriber sub = new CollectingSubscriber();
        fx.chatService.chatStream(userId, fx.request(sessionId, "grace")).subscribeWith(sub);
        assertTrue(fx.model.awaitFirstChunk(5_000), "model did not emit its first chunk");
        String key = awaitCheckpointKey(sub);
        assertTrue(fx.lockRegistry.isActive(userId, sessionId), "turn lock must be held while streaming");

        // Client disconnects mid-stream: within the grace period the upstream and turn lock stay alive.
        sub.dispose();
        assertTrue(awaitUntil(() -> fx.fakeStream.stateOf(key) != null, 1_000));
        assertEquals("STREAMING", fx.fakeStream.stateOf(key));
        assertEquals(1, fx.model.activeSubscriptions(), "upstream must stay alive during the grace period");
        assertTrue(fx.lockRegistry.isActive(userId, sessionId), "turn lock must be held during the grace period");

        // The model finishes in the background; the turn completes and persists exactly one done event.
        fx.model.releaseGate();
        assertTrue(awaitUntil(() -> "RESUMED".equals(fx.fakeStream.stateOf(key)), 5_000),
                "background turn did not finish with RESUMED state");
        assertTrue(awaitUntil(() -> !fx.lockRegistry.isActive(userId, sessionId), 3_000),
                "turn lock was not released after background completion");
        assertTrue(awaitUntil(() -> fx.model.activeSubscriptions() == 0, 3_000));

        List<AiCheckpointEvent> persisted = fx.fakeStream.eventsOf(key);
        long doneCount = persisted.stream().filter(e -> "done".equals(e.getEvent())).count();
        assertEquals(1, doneCount, "background completion must persist exactly one done event");
        assertEquals(0, countEvents(sub.snapshot(), "done"), "detached subscriber must not receive done");
    }

    @Test
    void graceExpirySuspendsStreamAndDisposesUpstream() throws Exception {
        SseFixture fx = SseFixture.createResumable(5, 200, true);
        Long userId = 2L;
        Long sessionId = 71L;

        CollectingSubscriber sub = new CollectingSubscriber();
        fx.chatService.chatStream(userId, fx.request(sessionId, "expire")).subscribeWith(sub);
        assertTrue(fx.model.awaitFirstChunk(5_000));
        String key = awaitCheckpointKey(sub);

        sub.dispose();

        assertTrue(awaitUntil(() -> "SUSPENDED".equals(fx.fakeStream.stateOf(key)), 5_000),
                "stream should be SUSPENDED after the grace period expires");
        assertTrue(awaitUntil(() -> fx.model.activeSubscriptions() == 0, 3_000),
                "upstream must be disposed once grace expires");
        assertTrue(awaitUntil(() -> !fx.lockRegistry.isActive(userId, sessionId), 3_000),
                "turn lock must be released once grace expires");
        assertEquals(0, fx.fakeStream.eventsOf(key).stream().filter(e -> "done".equals(e.getEvent())).count(),
                "suspended stream must not persist done");
    }

    @Test
    void liveReconnectReplaysMissedEventsAndTailsToSingleDone() throws Exception {
        SseFixture fx = SseFixture.createResumable(6, 3_000, true);
        Long userId = 3L;
        Long sessionId = 72L;

        CollectingSubscriber first = new CollectingSubscriber();
        fx.chatService.chatStream(userId, fx.request(sessionId, "resume")).subscribeWith(first);
        assertTrue(fx.model.awaitFirstChunk(5_000));
        String key = awaitCheckpointKey(first);
        assertTrue(awaitUntil(() -> first.snapshot().stream().anyMatch(e -> "token".equals(eventName(e))), 3_000));
        int lastSeq = first.snapshot().stream().mapToInt(SseResumeTest::idOf).max().orElse(0);
        assertTrue(lastSeq >= 2, "meta + first token must carry seq ids, got lastSeq=" + lastSeq);

        first.dispose();

        // Simulate a token persisted while the client was disconnected (missed by the old connection).
        fx.fakeStream.appendEvent(key, "token", Map.of("content", "missed"));

        CollectingSubscriber resumed = new CollectingSubscriber();
        fx.chatService.resumeStream(userId, key, lastSeq).subscribeWith(resumed);

        assertTrue(awaitUntil(() -> resumed.snapshot().stream().anyMatch(e -> "resume".equals(eventName(e))), 3_000),
                "resume stream must emit a resume event");
        assertTrue(awaitUntil(() -> resumed.snapshot().stream().anyMatch(e -> "token".equals(eventName(e))), 3_000),
                "resume stream must replay persisted events with seq > lastSeq immediately");

        // Let the paused upstream emit the remaining chunks; the resumed connection tails them live.
        fx.model.releaseGate();
        assertTrue(resumed.awaitTerminal(8_000), "resumed stream did not terminate");

        List<ServerSentEvent<Object>> events = resumed.snapshot();
        assertEquals("meta", eventName(events.get(0)), "resume stream must start with meta");
        assertEquals("resume", eventName(events.get(1)), "resume stream must emit resume right after meta");
        Map<String, Object> meta = dataMap(events.get(0));
        assertEquals(Boolean.TRUE, meta.get("resumed"));
        assertEquals(key, meta.get("checkpointKey"));
        assertEquals("LIVE_RECONNECT", dataMap(events.get(1)).get("mode"));

        assertEquals(1, countEvents(events, "done"), "exactly one done event");
        assertEquals("done", eventName(events.get(events.size() - 1)), "done must be the last event");

        // All replayed/tailed events carry strictly increasing seq ids greater than the client watermark.
        List<Integer> ids = events.stream().map(SseResumeTest::idOf).filter(i -> i > 0).toList();
        assertFalse(ids.isEmpty());
        assertTrue(ids.stream().allMatch(i -> i > lastSeq), "replay must only include seq > lastSeq: " + ids);
        for (int i = 1; i < ids.size(); i++) {
            assertTrue(ids.get(i) > ids.get(i - 1), "seq ids must be strictly increasing: " + ids);
        }

        String resumedText = events.stream()
                .filter(e -> "token".equals(eventName(e)))
                .map(SseSupport::tokenContent)
                .reduce("", String::concat);
        assertEquals("missedtoken#1token#2token#3token#4token#5", resumedText,
                "resumed stream must replay the missed token, not duplicate token#0, and deliver every remaining chunk");

        assertTrue(awaitUntil(() -> "RESUMED".equals(fx.fakeStream.stateOf(key)), 3_000));
        assertTrue(awaitUntil(() -> !fx.lockRegistry.isActive(userId, sessionId), 3_000),
                "turn lock must be released when the resumed turn completes");
    }

    @Test
    void explicitStopDisposesImmediatelyAndReleasesLock() throws Exception {
        SseFixture fx = SseFixture.createResumable(5, 5_000, true);
        Long userId = 4L;
        Long sessionId = 73L;

        CollectingSubscriber sub = new CollectingSubscriber();
        fx.chatService.chatStream(userId, fx.request(sessionId, "stop me")).subscribeWith(sub);
        assertTrue(fx.model.awaitFirstChunk(5_000));
        String key = awaitCheckpointKey(sub);

        assertFalse(fx.chatService.stopStream(999L, key), "a different user must not stop this stream");
        assertTrue(fx.chatService.stopStream(userId, key), "owner stop must succeed");

        assertTrue(awaitUntil(() -> fx.model.activeSubscriptions() == 0, 2_000),
                "explicit stop must dispose the upstream immediately");
        assertTrue(awaitUntil(() -> !fx.lockRegistry.isActive(userId, sessionId), 2_000),
                "explicit stop must release the turn lock");
        assertEquals("STOPPED", fx.fakeStream.stateOf(key));
        assertEquals(0, fx.fakeStream.eventsOf(key).stream().filter(e -> "done".equals(e.getEvent())).count(),
                "stopped stream must not persist done");
    }

    @Test
    void resumeRejectsCrossUserUnknownKeyAndForeignLiveStream() {
        SseFixture fx = SseFixture.createResumable(3, 1_000, false);
        Long userId = 5L;
        List<ServerSentEvent<Object>> events = fx.chatService.chatStream(userId, fx.request(74L, "owned"))
                .collectList().block(Duration.ofSeconds(10));
        assertNotNull(events);
        String key = String.valueOf(dataMap(events.get(0)).get("checkpointKey"));
        assertNotNull(key);
        assertTrue(key.startsWith("chk_"));

        List<ServerSentEvent<Object>> foreign = fx.chatService.resumeStream(999L, key, 0)
                .collectList().block(Duration.ofSeconds(10));
        assertEquals(1, foreign.size());
        assertEquals("error", eventName(foreign.get(0)));
        assertEquals((long) com.agent.platform.service.ChatService.RESUME_NOT_FOUND_CODE, errorCode(foreign.get(0)));

        List<ServerSentEvent<Object>> missing = fx.chatService.resumeStream(userId, "chk_missing", 0)
                .collectList().block(Duration.ofSeconds(10));
        assertEquals(1, missing.size());
        assertEquals("error", eventName(missing.get(0)));
        assertEquals((long) com.agent.platform.service.ChatService.RESUME_NOT_FOUND_CODE, errorCode(missing.get(0)));

        // A STREAMING row not live on this JVM (e.g. owned by another instance) is a retryable conflict.
        String foreignLiveKey = fx.fakeStream.openStream(userId, 75L, 10L, "trace", 1L);
        List<ServerSentEvent<Object>> conflict = fx.chatService.resumeStream(userId, foreignLiveKey, 0)
                .collectList().block(Duration.ofSeconds(10));
        assertEquals(1, conflict.size());
        assertEquals("error", eventName(conflict.get(0)));
        assertEquals((long) com.agent.platform.service.ChatService.RESUME_CONFLICT_CODE, errorCode(conflict.get(0)));
    }

    @Test
    void resumeAfterCompletionReplaysPersistedEventsFromLastSeq() {
        SseFixture fx = SseFixture.createResumable(3, 1_000, false);
        Long userId = 6L;
        List<ServerSentEvent<Object>> live = fx.chatService.chatStream(userId, fx.request(76L, "done already"))
                .collectList().block(Duration.ofSeconds(10));
        assertNotNull(live);
        String key = String.valueOf(dataMap(live.get(0)).get("checkpointKey"));
        int total = fx.fakeStream.lastSeqOf(key);
        assertEquals(5, total, "meta + 3 tokens + done expected in the event log");

        List<ServerSentEvent<Object>> replay = fx.chatService.resumeStream(userId, key, 0)
                .collectList().block(Duration.ofSeconds(10));
        assertNotNull(replay);
        assertEquals("meta", eventName(replay.get(0)));
        assertEquals(Boolean.TRUE, dataMap(replay.get(0)).get("resumed"));
        assertEquals(Boolean.TRUE, dataMap(replay.get(0)).get("replayOnly"));
        assertEquals(total, replay.size() - 1, "all persisted events must be replayed");
        assertEquals(1, countEvents(replay, "done"), "exactly one done event on replay");
        assertEquals(total, idOf(replay.get(replay.size() - 1)), "last replayed event must be the persisted done");

        List<ServerSentEvent<Object>> partial = fx.chatService.resumeStream(userId, key, 3)
                .collectList().block(Duration.ofSeconds(10));
        assertNotNull(partial);
        assertEquals(3, partial.size(), "synthetic meta + persisted events with seq > 3");
        assertTrue(partial.stream().filter(e -> idOf(e) > 0).allMatch(e -> idOf(e) > 3));
        assertEquals("done", eventName(partial.get(partial.size() - 1)));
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
