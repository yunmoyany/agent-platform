package com.agent.platform.ssebackpressure;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.http.codec.ServerSentEvent;

import java.time.Duration;
import java.util.List;

import static com.agent.platform.ssebackpressure.SseSupport.countEvents;
import static com.agent.platform.ssebackpressure.SseSupport.dataMap;
import static com.agent.platform.ssebackpressure.SseSupport.eventName;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SSE state-machine invariants for the normal and model-error paths:
 * <ul>
 *   <li>Normal: {@code meta} is first, tokens stream before the single terminal {@code done};
 *       exactly one {@code done}, no {@code error}.</li>
 *   <li>Error: after {@code meta} the stream emits a terminal {@code error}; no {@code token} or
 *       second terminal appears after it.</li>
 * </ul>
 * A violated sequence would corrupt the frontend message list / backend deserializer.
 */
@Timeout(30)
class SseEventSequenceTest {

    @Test
    void normalStreamEmitsMetaFirstTokensThenSingleDone() {
        SseFixture fx = SseFixture.create(20);
        List<ServerSentEvent<Object>> events = fx.chatService.chatStream(11L, fx.request(55L, "sequence normal"))
                .collectList()
                .block(Duration.ofSeconds(10));

        assertNotNull(events);
        assertTrue(events.size() >= 2, "meta + tokens + done expected");

        assertEquals("meta", eventName(events.get(0)), "first SSE event must be meta");
        assertEquals(1, countEvents(events, "done"), "exactly one done event");
        assertEquals(0, countEvents(events, "error"), "no error event on normal path");
        assertEquals("done", eventName(events.get(events.size() - 1)), "last SSE event must be done");

        int lastTokenIndex = -1;
        int doneIndex = -1;
        for (int i = 0; i < events.size(); i++) {
            String name = eventName(events.get(i));
            if ("token".equals(name)) lastTokenIndex = i;
            if ("done".equals(name)) doneIndex = i;
        }
        assertTrue(lastTokenIndex >= 0, "at least one token expected");
        assertTrue(lastTokenIndex < doneIndex, "a token arrived after the done event");

        assertNotNull(dataMap(events.get(0)).get("sessionId"), "meta must carry sessionId");
    }

    @Test
    void modelErrorEmitsTerminalErrorWithoutTrailingTokenOrDone() {
        SseFixture fx = SseFixture.create(0, new RuntimeException("boom-upstream"));
        List<ServerSentEvent<Object>> events = fx.chatService.chatStream(12L, fx.request(56L, "sequence error"))
                .collectList()
                .block(Duration.ofSeconds(10));

        assertNotNull(events);
        assertEquals("meta", eventName(events.get(0)), "first SSE event must be meta even on error");
        assertEquals(1, countEvents(events, "error"), "exactly one terminal error event");
        assertEquals(0, countEvents(events, "token"), "no token may arrive on the model-error path");
        assertEquals(0, countEvents(events, "done"), "no done may follow the error event");

        int errorIndex = -1;
        for (int i = 0; i < events.size(); i++) {
            if ("error".equals(eventName(events.get(i)))) errorIndex = i;
        }
        assertEquals(events.size() - 1, errorIndex, "error event must be the last event");
    }
}
