package com.agent.platform.ssebackpressure;

import org.springframework.http.codec.ServerSentEvent;

import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

/**
 * Small deterministic helpers for SSE assertions: event/data extraction and bounded condition
 * polling (no fixed sleeping to guess timing).
 */
final class SseSupport {

    private SseSupport() {
    }

    static String eventName(ServerSentEvent<Object> ev) {
        return ev == null ? null : ev.event();
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> dataMap(ServerSentEvent<Object> ev) {
        if (ev != null && ev.data() instanceof Map<?, ?> m) {
            return (Map<String, Object>) m;
        }
        return Map.of();
    }

    static String tokenContent(ServerSentEvent<Object> ev) {
        Object v = dataMap(ev).get("content");
        return v == null ? null : String.valueOf(v);
    }

    static Long errorCode(ServerSentEvent<Object> ev) {
        Object v = dataMap(ev).get("code");
        return v == null ? null : ((Number) v).longValue();
    }

    static long countEvents(List<ServerSentEvent<Object>> events, String name) {
        return events.stream().filter(e -> name.equals(eventName(e))).count();
    }

    /**
     * Polls until the condition holds or the deadline elapses; busy-waits in short 20 ms slices.
     * Returns true once satisfied, false on timeout.
     */
    static boolean awaitUntil(BooleanSupplier condition, long timeoutMillis) {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return condition.getAsBoolean();
    }
}
