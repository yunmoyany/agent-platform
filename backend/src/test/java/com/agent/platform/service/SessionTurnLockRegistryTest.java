package com.agent.platform.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Reentrancy guard coverage: claim once, reject second claim, release restores availability,
 * and different user/session keys do not interfere.
 */
class SessionTurnLockRegistryTest {

    @Test
    void claimOnceRejectsSecondClaimAndReleaseRestores() {
        SessionTurnLockRegistry registry = new SessionTurnLockRegistry();

        assertTrue(registry.tryAcquire(1L, 100L));
        assertTrue(registry.isActive(1L, 100L));
        assertFalse(registry.tryAcquire(1L, 100L), "second claim on same session must be rejected");

        registry.release(1L, 100L);
        assertFalse(registry.isActive(1L, 100L));
        assertTrue(registry.tryAcquire(1L, 100L), "claim must be available again after release");
    }

    @Test
    void differentSessionAndUserAreIndependent() {
        SessionTurnLockRegistry registry = new SessionTurnLockRegistry();
        assertTrue(registry.tryAcquire(1L, 100L));
        assertTrue(registry.tryAcquire(1L, 101L), "different session must not be blocked");
        assertTrue(registry.tryAcquire(2L, 100L), "different user must not be blocked");

        registry.release(1L, 100L);
        assertFalse(registry.isActive(1L, 100L));
        assertTrue(registry.isActive(1L, 101L));
        assertTrue(registry.isActive(2L, 100L));
    }

    @Test
    void nullKeyNeverClaims() {
        SessionTurnLockRegistry registry = new SessionTurnLockRegistry();
        assertFalse(registry.tryAcquire(null, 100L));
        assertFalse(registry.tryAcquire(1L, null));
        registry.release(null, 100L);
        registry.release(1L, null);
    }
}
