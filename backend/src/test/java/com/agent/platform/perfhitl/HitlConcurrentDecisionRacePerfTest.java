package com.agent.platform.perfhitl;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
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
 * Pressure / concurrency correctness for the HITL decision CAS.
 *
 * <p>Invariants under stampede:</p>
 * <ul>
 *   <li>Distinct approvals: every row is decided exactly once, the winning side fires the
 *       checkpoint resolution hook and the Pub/Sub broadcast exactly once per row.</li>
 *   <li>Many contenders on one approval: exactly one wins the DB CAS; every loser gets a
 *       {@code CONFLICT} and must not fire a duplicate resolution hook or second broadcast; the
 *       row ends in a single terminal state with a single recorded transition.</li>
 * </ul>
 *
 * <p>Throughput / elapsed time are printed only as a report; no tight wall-clock threshold is
 * asserted (loaded-machine jitter would otherwise produce random CI reds). A {@link Timeout}
 * guards against deadlock/hang.</p>
 */
@Timeout(30)
class HitlConcurrentDecisionRacePerfTest {

    private static final int DISTINCT_ROWS = 100;
    private static final int CONTENTION = 100;

    private record Outcome(boolean success, ErrorCode code) {
        static Outcome ok() {
            return new Outcome(true, null);
        }

        static Outcome conflict(ErrorCode code) {
            return new Outcome(false, code);
        }
    }

    @Test
    void hundredDistinctApprovalsAreEachDecidedExactlyOnce() throws Exception {
        HitlPerfHarness h = HitlPerfHarness.create();
        List<String> ids = IntStream.range(0, DISTINCT_ROWS)
                .mapToObj(i -> h.newPending("trace-distinct-" + i)).toList();

        ExecutorService pool = Executors.newFixedThreadPool(DISTINCT_ROWS);
        CyclicBarrier barrier = new CyclicBarrier(DISTINCT_ROWS);
        List<Future<Outcome>> futures = new ArrayList<>();
        long t0 = System.nanoTime();

        try {
            for (String id : ids) {
                futures.add(pool.submit(() -> {
                    barrier.await();
                    try {
                        h.service.decide(7L, id, true, "ok");
                        return Outcome.ok();
                    } catch (BusinessException e) {
                        return Outcome.conflict(e.getErrorCode());
                    }
                }));
            }
            int success = 0;
            int conflict = 0;
            for (Future<Outcome> f : futures) {
                if (f.get(10, TimeUnit.SECONDS).success()) {
                    success++;
                } else {
                    conflict++;
                }
            }
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000;

            assertEquals(DISTINCT_ROWS, success, "every distinct approval must be decided");
            assertEquals(0, conflict, "no CAS conflict expected on distinct rows");
            assertEquals(DISTINCT_ROWS, h.checkpointResolved.get(),
                    "resolution hook must fire exactly once per row");
            assertEquals(DISTINCT_ROWS, h.pubsubSent.get(),
                    "Pub/Sub broadcast must fire exactly once per row");
            for (String id : ids) {
                assertEquals("APPROVED", h.store.get(id).getStatus());
                assertEquals(List.of("APPROVED"), h.history.get(id),
                        "row must have a single terminal transition");
            }
            System.out.printf("PERF distinct approvals: %d decisions in %d ms (~%,d ops/s)%n",
                    DISTINCT_ROWS, elapsedMs, DISTINCT_ROWS * 1000 / Math.max(1, elapsedMs));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void hundredContendersOnOneRowProduceExactlyOneWinner() throws Exception {
        HitlPerfHarness h = HitlPerfHarness.create();
        String id = h.newPending("trace-contention");

        ExecutorService pool = Executors.newFixedThreadPool(CONTENTION);
        CyclicBarrier barrier = new CyclicBarrier(CONTENTION);
        List<Future<Outcome>> futures = new ArrayList<>();
        long t0 = System.nanoTime();

        try {
            for (int i = 0; i < CONTENTION; i++) {
                boolean approved = i % 2 == 0;
                futures.add(pool.submit(() -> {
                    barrier.await();
                    try {
                        h.service.decide(7L, id, approved, "double-click");
                        return Outcome.ok();
                    } catch (BusinessException e) {
                        return Outcome.conflict(e.getErrorCode());
                    }
                }));
            }
            int success = 0;
            int conflict = 0;
            for (Future<Outcome> f : futures) {
                Outcome o = f.get(10, TimeUnit.SECONDS);
                if (o.success()) {
                    success++;
                } else {
                    conflict++;
                    assertEquals(ErrorCode.CONFLICT, o.code(),
                            "CAS loser must report CONFLICT, not a generic error");
                }
            }
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000;

            assertEquals(1, success, "exactly one contender may win the CAS");
            assertEquals(CONTENTION - 1, conflict, "all other contenders must lose the CAS");
            assertEquals(1, h.checkpointResolved.get(),
                    "resolution hook must fire exactly once for the single winner");
            assertEquals(1, h.pubsubSent.get(),
                    "only one Pub/Sub broadcast may be produced for the approval");

            String status = h.store.get(id).getStatus();
            assertTrue("APPROVED".equals(status) || "REJECTED".equals(status),
                    "winner status must be a legal terminal: " + status);
            assertEquals(1, h.history.get(id).size(),
                    "the row must record a single terminal transition, no double-decision");
            System.out.printf("PERF single-row contention: %d contenders, 1 winner in %d ms%n",
                    CONTENTION, elapsedMs);
        } finally {
            pool.shutdownNow();
        }
    }
}
