package com.agent.platform.perfhitl;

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
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pub/Sub storm consistency: duplicate, out-of-order and stale broadcasts must never override the
 * DB terminal state, and the pending holder map must stay bounded under high message frequency.
 *
 * <p>The service re-reads the DB on every Pub/Sub hint (DB is the single source of truth at the
 * boundary), so a stale payload claiming the opposite decision is reconciled back to the DB
 * state. This test storms the listener with repeated truthful + stale messages concurrently and
 * asserts:</p>
 * <ul>
 *   <li>every row keeps its committed DB terminal state;</li>
 *   <li>the pending holder map does not grow per message (bounded by the number of approvals);</li>
 *   <li>blank, malformed and id-less payloads are tolerated without throwing or spinning.</li>
 * </ul>
 *
 * <p>No wall-clock throughput threshold is asserted; {@link Timeout} guards against a CPU spin.</p>
 */
@Timeout(30)
class HitlPubsubStormPerfTest {

    private static final int ROWS = 20;
    private static final int STORM_THREADS = 50;
    private static final int REPEATS = 3;

    private static String payload(String approvalId, boolean approved, String status) {
        return "{\"approvalId\":\"" + approvalId + "\","
                + "\"approved\":" + approved + ","
                + "\"status\":\"" + status + "\","
                + "\"note\":\"broadcast\"}";
    }

    @Test
    void stormOfDuplicateAndStaleMessagesDoesNotOverrideDbState() throws Exception {
        HitlPerfHarness h = HitlPerfHarness.create();
        List<String> ids = IntStream.range(0, ROWS)
                .mapToObj(i -> h.newPending("trace-storm-" + i)).toList();

        // Commit the approved decisions to the DB up front (authoritative terminal state).
        for (String id : ids) {
            h.service.decide(7L, id, true, "ok");
        }
        int baselineHolders = h.pendingHolderCount();

        ExecutorService pool = Executors.newFixedThreadPool(STORM_THREADS);
        CyclicBarrier barrier = new CyclicBarrier(STORM_THREADS);
        List<Future<?>> futures = new ArrayList<>();
        long t0 = System.nanoTime();

        try {
            for (int t = 0; t < STORM_THREADS; t++) {
                futures.add(pool.submit(() -> {
                    barrier.await();
                    for (int r = 0; r < REPEATS; r++) {
                        for (String id : ids) {
                            // Truthful replay
                            h.service.onPubSubMessage(payload(id, true, "APPROVED"));
                            // Stale / out-of-order hint claiming the opposite decision
                            h.service.onPubSubMessage(payload(id, false, "REJECTED"));
                        }
                    }
                    return null;
                }));
            }
            for (Future<?> f : futures) {
                f.get(15, TimeUnit.SECONDS);
            }
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000;

            for (String id : ids) {
                assertEquals("APPROVED", h.store.get(id).getStatus(),
                        "stale REJECTED broadcast must not override DB APPROVED: " + id);
            }
            assertTrue(h.pendingHolderCount() <= baselineHolders,
                    "pending holder map must stay bounded by approval count, got "
                            + h.pendingHolderCount());
            System.out.printf("PERF pub/sub storm: %d threads x %d repeats x %d rows = %d messages in %d ms%n",
                    STORM_THREADS, REPEATS, ROWS, STORM_THREADS * REPEATS * ROWS, elapsedMs);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void malformedAndIdLessPayloadsAreTolerated() throws Exception {
        HitlPerfHarness h = HitlPerfHarness.create();
        h.newPending("trace-invalid");

        // Must not throw, must not spin.
        h.service.onPubSubMessage("");
        h.service.onPubSubMessage("   ");
        h.service.onPubSubMessage("not-json{");
        h.service.onPubSubMessage("{\"approvalId\":\"\"}");
        h.service.onPubSubMessage("{\"approvalId\":\"apr_missing\",\"approved\":true}");

        assertTrue(h.pendingHolderCount() <= 1, "invalid payloads must not register holders");
    }
}
