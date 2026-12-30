package com.agent.platform.service;

import com.agent.platform.entity.AiMcpServer;
import com.agent.platform.mapper.McpServerMapper;
import com.agent.platform.service.McpClientService.SseSession;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * Wave C #3, scenario 3: MCP SSE session pool under 100 concurrent borrows across tenants and
 * servers.
 *
 * <p>Invariants verified against the production pool (McpClientService):
 * <ul>
 *   <li>Composite key {@code userId:serverId} keeps sessions strictly per-tenant; same server id
 *       under two users yields two independent pooled sessions.</li>
 *   <li>Concurrent borrows of the same key create at most one session (double-checked locking /
 *       single-flight); no leaked duplicate connection.</li>
 *   <li>Pool size never exceeds the configured {@code max-sessions}; {@code shutdownAll} empties
 *       the pool and closes every session.</li>
 * </ul>
 * No real network I/O: the SSE opener is stubbed to an in-memory session.
 */
@Timeout(60)
class McpPoolIsolationPerfTest {

    private static AiMcpServer server(long userId, long id) {
        AiMcpServer s = new AiMcpServer();
        s.setId(id);
        s.setUserId(userId);
        s.setEndpointUrl("http://127.0.0.1:" + id + "/sse");
        s.setTransportType("SSE");
        s.setEnabled(1);
        return s;
    }

    /** Service whose SSE opener never touches the network; records opener calls per pool key. */
    static final class TestableMcpService extends McpClientService {
        final AtomicInteger opens = new AtomicInteger();
        final Map<String, AtomicInteger> opensByKey = new ConcurrentHashMap<>();

        TestableMcpService(int maxSessions, long idleTimeoutSeconds) {
            super(mock(McpServerMapper.class), new ObjectMapper(), maxSessions, idleTimeoutSeconds);
        }

        @Override
        protected SseSession openSseSession(AiMcpServer server, Map<String, String> headers) {
            opens.incrementAndGet();
            opensByKey.computeIfAbsent(poolKey(server), k -> new AtomicInteger()).incrementAndGet();
            return new SseSession(server.getId(), server.getEndpointUrl(), headers);
        }
    }

    @Test
    void hundredConcurrentBorrowsAreSingleFlightAndTenantIsolated() throws Exception {
        TestableMcpService svc = new TestableMcpService(200, 300);
        int threads = 100;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicInteger errors = new AtomicInteger();
        Map<String, SseSession> byKey = new ConcurrentHashMap<>();

        try {
            for (int i = 0; i < threads; i++) {
                final long userId = i / 10 + 1;   // 10 tenants
                final long serverId = i % 10 + 1;  // 10 servers -> 100 distinct combos
                Future<?> f = pool.submit(() -> {
                    try {
                        SseSession session = svc.getOrCreateSseSession(server(userId, serverId), Map.of());
                        byKey.put(svc.poolKey(server(userId, serverId)), session);
                    } catch (Exception e) {
                        errors.incrementAndGet();
                    } finally {
                        done.countDown();
                    }
                });
                f.get(10, TimeUnit.SECONDS);
            }
            assertTrue(done.await(10, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }

        assertEquals(0, errors.get());
        assertEquals(100, svc.poolSize(), "every combo should hold one pooled session");
        assertEquals(100, svc.opens.get(), "no opener may build a duplicate connection for a key");
        for (AtomicInteger count : svc.opensByKey.values()) {
            assertEquals(1, count.get(), "same-key concurrent borrow must be single-flight");
        }
        assertEquals(100, byKey.size());

        // Tenant isolation: identical server id under two different users is not shared.
        SseSession a = svc.getOrCreateSseSession(server(1, 1), Map.of());
        SseSession b = svc.getOrCreateSseSession(server(2, 1), Map.of());
        assertNotSame(a, b);
        assertNotEquals(svc.poolKey(server(1, 1)), svc.poolKey(server(2, 1)));
    }

    @Test
    void poolStaysBoundedUnderHundredConcurrentBorrows() throws Exception {
        TestableMcpService svc = new TestableMcpService(16, 300);
        int threads = 100;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicInteger errors = new AtomicInteger();

        try {
            for (int i = 0; i < threads; i++) {
                final long serverId = i + 1;
                pool.submit(() -> {
                    try {
                        svc.getOrCreateSseSession(server(1, serverId), Map.of());
                    } catch (Exception e) {
                        errors.incrementAndGet();
                    } finally {
                        done.countDown();
                    }
                });
            }
            assertTrue(done.await(10, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }

        assertEquals(0, errors.get());
        assertTrue(svc.poolSize() <= 16, "pool must never exceed max-sessions=16");

        svc.shutdownAll();
        assertEquals(0, svc.poolSize(), "shutdownAll must empty the pool");
    }

    @Test
    void shutdownAllClosesEveryPooledSession() throws Exception {
        TestableMcpService svc = new TestableMcpService(16, 300);
        for (long id = 1; id <= 5; id++) {
            svc.getOrCreateSseSession(server(3, id), Map.of());
        }
        assertEquals(5, svc.poolSize());

        svc.shutdownAll();
        assertEquals(0, svc.poolSize());
        for (long id = 1; id <= 5; id++) {
            assertTrue(svc.isSessionClosed(svc.poolKey(server(3, id))),
                    "evicted session should be closed after shutdownAll");
        }
    }
}
