package com.agent.platform.service;

import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Reentrancy guard: prevents two in-flight streaming turns on the same user+session from racing
 * (duplicate user messages, interleaved history, counter drift). The lock is always released from
 * the stream's {@code doFinally}, which covers onComplete / onError / cancel all three paths.
 */
@Component
public class SessionTurnLockRegistry {

    /** SSE error code emitted when another turn on the same session is still in progress. */
    public static final int TURN_IN_PROGRESS_CODE = 4090;

    private final Set<String> active = ConcurrentHashMap.newKeySet();

    /**
     * Atomically claims the turn lock for this user+session. Returns false when another turn holds it.
     */
    public boolean tryAcquire(Long userId, Long sessionId) {
        if (userId == null || sessionId == null) return false;
        return active.add(key(userId, sessionId));
    }

    public void release(Long userId, Long sessionId) {
        if (userId == null || sessionId == null) return;
        active.remove(key(userId, sessionId));
    }

    public boolean isActive(Long userId, Long sessionId) {
        if (userId == null || sessionId == null) return false;
        return active.contains(key(userId, sessionId));
    }

    private String key(Long userId, Long sessionId) {
        return userId + ":" + sessionId;
    }
}
