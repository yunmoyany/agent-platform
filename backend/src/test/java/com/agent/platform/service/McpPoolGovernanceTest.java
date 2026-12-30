package com.agent.platform.service;

import com.agent.platform.entity.AiMcpServer;
import com.agent.platform.mapper.McpServerMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.agent.platform.service.McpClientService.SseSession;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * Pool governance tests for the MCP SSE session pool:
 * bounded capacity with LRU eviction, idle TTL reclamation, failure invalidation + rebuild,
 * tenant-isolated composite keys, graceful shutdown, and concurrent-borrow thread safety.
 * No real network I/O: the SSE transport opener is stubbed to return an in-memory session.
 */
class McpPoolGovernanceTest {

    private static final long USER_A = 7L;
    private static final long USER_B = 8L;

    private static AiMcpServer server(long userId, long id) {
        AiMcpServer s = new AiMcpServer();
        s.setId(id);
        s.setUserId(userId);
        s.setEndpointUrl("http://127.0.0.1:" + id + "/sse");
        s.setTransportType("SSE");
        s.setEnabled(1);
        return s;
    }

    /** Service whose SSE opener never touches the network. */
    static final class TestableMcpService extends McpClientService {
        TestableMcpService(int maxSessions, double idleTimeoutSeconds) {
            super(mock(McpServerMapper.class), new ObjectMapper(), maxSessions, (long) idleTimeoutSeconds);
        }

        @Override
        protected SseSession openSseSession(AiMcpServer server, Map<String, String> headers) {
            return new SseSession(server.getId(), server.getEndpointUrl(), headers);
        }
    }

    @Test
    void reusesCachedSessionForSameServer() throws Exception {
        TestableMcpService svc = new TestableMcpService(8, 300);
        AiMcpServer s = server(USER_A, 10);
        SseSession first = svc.getOrCreateSseSession(s, Map.of());
        SseSession second = svc.getOrCreateSseSession(s, Map.of());
        assertSame(first, second);
        assertEquals(1, svc.poolSize());
        assertFalse(first.isClosed());
    }

    @Test
    void poolCapacityEvictsLeastRecentlyUsed() throws Exception {
        TestableMcpService svc = new TestableMcpService(3, 300);
        for (long id = 1; id <= 5; id++) {
            svc.getOrCreateSseSession(server(USER_A, id), Map.of());
            Thread.sleep(6); // distinct lastActive timestamps so LRU victim is deterministic
        }
        assertEquals(3, svc.poolSize());
        // Oldest (server 1) must have been evicted by LRU; recent survivors stay pooled.
        assertTrue(svc.isSessionClosed(svc.poolKey(server(USER_A, 1))));
        assertFalse(svc.isSessionClosed(svc.poolKey(server(USER_A, 5))));
    }

    @Test
    void idleTimeoutClosesAndRemovesExpiredSession() throws Exception {
        TestableMcpService svc = new TestableMcpService(8, 0.05);
        AiMcpServer s = server(USER_A, 20);
        svc.getOrCreateSseSession(s, Map.of());
        Thread.sleep(120);
        svc.evictIdleSessions();
        assertEquals(0, svc.poolSize());
    }

    @Test
    void compositeKeyIsTenantIsolated() throws Exception {
        TestableMcpService svc = new TestableMcpService(8, 300);
        String keyA = svc.poolKey(server(USER_A, 10));
        String keyB = svc.poolKey(server(USER_B, 10));
        assertEquals("7:10", keyA);
        assertNotEquals(keyA, keyB);

        // Same numeric id under two different users yields two independent pooled sessions.
        svc.getOrCreateSseSession(server(USER_A, 10), Map.of());
        svc.getOrCreateSseSession(server(USER_B, 10), Map.of());
        assertEquals(2, svc.poolSize());
    }

    @Test
    void invalidatedSessionIsRemovedAndRebuiltOnNextBorrow() throws Exception {
        TestableMcpService svc = new TestableMcpService(8, 300);
        AiMcpServer s = server(USER_A, 30);
        SseSession first = svc.getOrCreateSseSession(s, Map.of());
        svc.invalidateSession(s);
        assertEquals(0, svc.poolSize());
        SseSession rebuilt = svc.getOrCreateSseSession(s, Map.of());
        assertNotSame(first, rebuilt);
        assertFalse(rebuilt.isClosed());
    }

    @Test
    void shutdownClosesEveryPooledSession() throws Exception {
        TestableMcpService svc = new TestableMcpService(8, 300);
        for (long id = 1; id <= 3; id++) {
            svc.getOrCreateSseSession(server(USER_A, id), Map.of());
        }
        assertEquals(3, svc.poolSize());
        assertDoesNotThrow(svc::shutdownAll);
        assertEquals(0, svc.poolSize());
    }

    @Test
    void concurrentBorrowIsThreadSafeAndBounded() throws Exception {
        TestableMcpService svc = new TestableMcpService(8, 300);
        int threads = 16;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicInteger errors = new AtomicInteger();
        try {
            for (int i = 0; i < threads; i++) {
                final long id = i;
                pool.submit(() -> {
                    try {
                        svc.getOrCreateSseSession(server(USER_A, id), Map.of());
                    } catch (Exception e) {
                        errors.incrementAndGet();
                    } finally {
                        done.countDown();
                    }
                });
            }
            assertTrue(done.await(10, TimeUnit.SECONDS));
            assertEquals(0, errors.get());
            assertTrue(svc.poolSize() <= 8);
        } finally {
            pool.shutdownNow();
            svc.shutdownAll();
        }
    }
}
