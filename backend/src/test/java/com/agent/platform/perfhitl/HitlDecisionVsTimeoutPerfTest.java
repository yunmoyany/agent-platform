package com.agent.platform.perfhitl;

import com.agent.platform.common.BusinessException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pressure / correctness for the decision-vs-timeout collision.
 *
 * <p>Invariants:</p>
 * <ul>
 *   <li>A row ends in exactly one legal terminal state ({@code APPROVED} / {@code REJECTED} /
 *       {@code TIMEOUT}); a late timeout sweep cannot overwrite an approved/rejected row, and a
 *       late decision cannot resurrect a timed-out row (no cross-state overwrite).</li>
 *   <li>After all suspended waiters complete, the internal pending Future holder map is drained
 *       with no residual leak.</li>
 * </ul>
 *
 * <p>The timeout sweep is exercised through the public {@code cancelPending} path (which performs
 * the same PENDING-&gt;TIMEOUT CAS as the deadline sweep). Elapsed time is printed as a report
 * only; {@link Timeout} guards against hangs.</p>
 */
@Timeout(30)
class HitlDecisionVsTimeoutPerfTest {

    private static final int ROWS = 60;

    @Test
    void decideVsTimeoutRaceLeavesOneUniqueTerminalStatePerRow() throws Exception {
        HitlPerfHarness h = HitlPerfHarness.create();
        List<String> ids = IntStream.range(0, ROWS)
                .mapToObj(i -> h.newPending("trace-timeout-" + i)).toList();

        int tasks = ROWS * 2;
        ExecutorService pool = Executors.newFixedThreadPool(tasks);
        CyclicBarrier barrier = new CyclicBarrier(tasks);
        List<Future<?>> futures = new ArrayList<>();
        long t0 = System.nanoTime();

        try {
            for (String id : ids) {
                // User decision contender
                futures.add(pool.submit(() -> {
                    barrier.await();
                    try {
                        h.service.decide(7L, id, true, "approve");
                    } catch (BusinessException expected) {
                        // lost the CAS to the timeout sweep — legitimate
                    }
                    return null;
                }));
                // Timeout-sweep contender (same PENDING -> TIMEOUT CAS as the deadline path)
                futures.add(pool.submit(() -> {
                    barrier.await();
                    h.service.cancelPending(id);
                    return null;
                }));
            }
            for (Future<?> f : futures) {
                f.get(10, TimeUnit.SECONDS);
            }
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000;

            for (String id : ids) {
                String status = h.store.get(id).getStatus();
                assertTrue("APPROVED".equals(status) || "TIMEOUT".equals(status),
                        "illegal terminal state: " + status);
                assertEquals(1, h.history.get(id).size(),
                        "no cross-state overwrite allowed on row " + id);
            }
            assertEquals(0, h.pendingHolderCount(), "pending Future holder must be drained");
            System.out.printf("PERF decide-vs-timeout: %d rows raced in %d ms%n", ROWS, elapsedMs);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void lateTimeoutDoesNotOverwriteApprovedAndLateDecisionDoesNotResurrectTimeout() {
        HitlPerfHarness h = HitlPerfHarness.create();

        // Direction 1: decision commits first, timeout sweep arrives late -> must stay APPROVED.
        String approved = h.newPending("trace-approved");
        h.service.decide(7L, approved, true, "ok");
        h.service.cancelPending(approved); // late sweep
        assertEquals("APPROVED", h.store.get(approved).getStatus());
        assertEquals(List.of("APPROVED"), h.history.get(approved));

        // Direction 2: timeout commits first, a late approve must be rejected -> must stay TIMEOUT.
        String timedOut = h.newPending("trace-timeout");
        h.service.cancelPending(timedOut);
        assertThrows(BusinessException.class,
                () -> h.service.decide(7L, timedOut, true, "late click"));
        assertEquals("TIMEOUT", h.store.get(timedOut).getStatus());
        assertEquals(List.of("TIMEOUT"), h.history.get(timedOut));
    }

    @Test
    void pendingHoldersAreDrainedAfterConcurrentAwaitAndDecide() throws Exception {
        HitlPerfHarness h = HitlPerfHarness.create();
        int rows = 40;
        List<String> ids = IntStream.range(0, rows)
                .mapToObj(i -> h.newPending("trace-await-" + i)).toList();

        ExecutorService pool = Executors.newFixedThreadPool(rows * 2);
        CyclicBarrier barrier = new CyclicBarrier(rows);
        List<Future<?>> awaitFutures = new ArrayList<>();

        try {
            // Suspend one waiter per row first, so the holder exists before decisions land.
            for (String id : ids) {
                awaitFutures.add(pool.submit(() -> h.service.awaitDecision(id, 30)));
            }
            for (String id : ids) {
                pool.submit(() -> {
                    barrier.await();
                    try {
                        h.service.decide(7L, id, true, "ok");
                    } catch (BusinessException expected) {
                        // already resolved
                    }
                    return null;
                });
            }
            for (Future<?> f : awaitFutures) {
                f.get(10, TimeUnit.SECONDS);
            }
            assertEquals(0, h.pendingHolderCount(),
                    "all pending Future holders must be removed after await completes");
        } finally {
            pool.shutdownNow();
        }
    }
}
