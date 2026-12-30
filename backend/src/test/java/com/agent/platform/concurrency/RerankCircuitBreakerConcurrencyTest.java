package com.agent.platform.concurrency;

import com.agent.platform.service.HybridSearchFusion;
import com.agent.platform.service.QwenRerankService;
import com.fasterxml.jackson.databind.JsonNode;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.web.client.ResourceAccessException;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Concurrency correctness tests for the Resilience4j circuit breaker in {@link QwenRerankService}.
 *
 * <p>Goals:
 * <ul>
 *   <li>After the breaker trips OPEN, 50 concurrent rerank requests must all fast-fallback to the
 *       Stage-1 RRF list, must not touch the failing upstream, and must not leak an uncaught
 *       exception or deadlock.</li>
 *   <li>A concurrent failure storm against a closed breaker must degrade safely: every caller
 *       receives the fallback list, no exception escapes the service boundary.</li>
 * </ul>
 */
@Timeout(30)
class RerankCircuitBreakerConcurrencyTest {

    private static final int OPEN_STORM = 50;
    private static final int FAILURE_STORM = 32;

    private List<HybridSearchFusion.FusedHit> stage1Hits() {
        return List.of(
                new HybridSearchFusion.FusedHit(1L, 1L, "a.md", 0, "doc A", 0.91, 0.015, "vector+keyword"),
                new HybridSearchFusion.FusedHit(2L, 1L, "b.md", 1, "doc B", 0.85, 0.011, "vector"),
                new HybridSearchFusion.FusedHit(3L, 1L, "c.md", 2, "doc C", 0.79, 0.009, "keyword"));
    }

    private CircuitBreaker breaker() {
        return CircuitBreaker.of("concurrencyRerankCb", CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(10)
                .minimumNumberOfCalls(5)
                .failureRateThreshold(50.0f)
                .slowCallDurationThreshold(Duration.ofSeconds(4))
                .slowCallRateThreshold(80.0f)
                .waitDurationInOpenState(Duration.ofSeconds(30))
                .permittedNumberOfCallsInHalfOpenState(3)
                .build());
    }

    /**
     * Breaker already OPEN: 50 concurrent callers must all take the fallback path
     * ({@code CallNotPermittedException} handled internally), return the original Stage-1 list
     * untouched, and never invoke the remote rerank API.
     */
    @Test
    void openCircuitServesFallbackSafelyToAllConcurrentCallers() throws Exception {
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();
        AtomicInteger remoteCalls = new AtomicInteger(0);
        CircuitBreaker cb = breaker();

        QwenRerankService service = new QwenRerankService(cb, metrics) {
            @Override
            public boolean isAvailable() {
                return true;
            }

            @Override
            protected JsonNode callRemoteRerankApi(String query, List<String> docs, int topN) {
                remoteCalls.incrementAndGet();
                throw new ResourceAccessException("DashScope rerank timeout (simulated)");
            }
        };

        List<HybridSearchFusion.FusedHit> stage1 = stage1Hits();

        // Trip the breaker with sequential failures first (mirrors production warm-up outage).
        for (int i = 0; i < 6; i++) {
            service.rerank("query", stage1, 3);
        }
        assertEquals("OPEN", service.getCircuitState(), "precondition: breaker must be OPEN");
        int remoteBeforeStorm = remoteCalls.get();
        assertTrue(remoteBeforeStorm >= 5);
        // Baseline: the trip-up calls themselves already recorded some fallbacks; measure the storm delta.
        double openBeforeStorm = metrics.counter("agent.rerank.fallback.total", "reason", "circuit_open").count();

        ExecutorService pool = Executors.newFixedThreadPool(OPEN_STORM);
        CyclicBarrier barrier = new CyclicBarrier(OPEN_STORM);
        List<Future<List<HybridSearchFusion.FusedHit>>> futures = new ArrayList<>();

        try {
            for (int i = 0; i < OPEN_STORM; i++) {
                futures.add(pool.submit(() -> {
                    barrier.await();
                    return service.rerank("query", stage1, 3);
                }));
            }

            List<List<HybridSearchFusion.FusedHit>> results = new ArrayList<>();
            for (Future<List<HybridSearchFusion.FusedHit>> f : futures) {
                // get() rethrows any exception that escaped the service -> test fails on leak/deadlock
                results.add(f.get(10, TimeUnit.SECONDS));
            }

            assertEquals(OPEN_STORM, results.size());
            for (List<HybridSearchFusion.FusedHit> out : results) {
                assertNotNull(out);
                assertEquals(stage1.size(), out.size(), "fallback must return the Stage-1 list");
                assertEquals("a.md", out.get(0).getFilename(), "fallback preserves original order");
                assertEquals("doc A", out.get(0).getContent());
            }
        } finally {
            pool.shutdownNow();
        }

        // OPEN state must short-circuit: zero additional remote calls during the concurrent storm.
        assertEquals(remoteBeforeStorm, remoteCalls.get(),
                "open breaker must not reach the failing upstream during concurrent calls");
        double openAfterStorm = metrics.counter("agent.rerank.fallback.total", "reason", "circuit_open").count();
        assertEquals(OPEN_STORM, openAfterStorm - openBeforeStorm, 1e-9,
                "every concurrent OPEN-state call must be recorded as a circuit_open fallback");
    }

    /**
     * Concurrent failure storm against a closed breaker: every call fails upstream, but the
     * service catches the exception and falls back; no uncaught exception reaches any caller,
     * no deadlock, and results remain the Stage-1 list.
     */
    @Test
    void concurrentFailureStormDegradesWithoutEscapingExceptions() throws Exception {
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();
        AtomicInteger remoteCalls = new AtomicInteger(0);
        CircuitBreaker cb = breaker();

        QwenRerankService service = new QwenRerankService(cb, metrics) {
            @Override
            public boolean isAvailable() {
                return true;
            }

            @Override
            protected JsonNode callRemoteRerankApi(String query, List<String> docs, int topN) {
                remoteCalls.incrementAndGet();
                throw new ResourceAccessException("DashScope rerank outage (simulated)");
            }
        };

        List<HybridSearchFusion.FusedHit> stage1 = stage1Hits();

        ExecutorService pool = Executors.newFixedThreadPool(FAILURE_STORM);
        CyclicBarrier barrier = new CyclicBarrier(FAILURE_STORM);
        List<Future<List<HybridSearchFusion.FusedHit>>> futures = new ArrayList<>();

        try {
            for (int i = 0; i < FAILURE_STORM; i++) {
                futures.add(pool.submit(() -> {
                    barrier.await();
                    return service.rerank("query", stage1, 3);
                }));
            }

            int fallbackResults = 0;
            for (Future<List<HybridSearchFusion.FusedHit>> f : futures) {
                List<HybridSearchFusion.FusedHit> out = f.get(10, TimeUnit.SECONDS);
                assertNotNull(out);
                assertEquals(stage1.size(), out.size());
                assertEquals("a.md", out.get(0).getFilename());
                fallbackResults++;
            }
            assertEquals(FAILURE_STORM, fallbackResults);
        } finally {
            pool.shutdownNow();
        }

        // All failures were handled internally: before the breaker trips they land on the
        // catch-and-fallback path (reason=error); once OPEN they short-circuit (reason=circuit_open).
        // Either way no exception escapes the service boundary.
        double errorFallbacks = metrics.counter("agent.rerank.fallback.total", "reason", "error").count();
        double openFallbacks = metrics.counter("agent.rerank.fallback.total", "reason", "circuit_open").count();
        assertEquals(FAILURE_STORM, errorFallbacks + openFallbacks, 1e-9,
                "every failed concurrent call must be covered by an internal fallback");
        assertTrue(errorFallbacks > 0, "early storm failures should take the error fallback path");
        assertTrue(openFallbacks > 0, "once OPEN, later storm calls should short-circuit");
        // Upstream is only reached for calls that pass the breaker; OPEN calls are short-circuited,
        // so attempts are fewer than the storm width but non-zero (breaker tripped on real failures).
        assertTrue(remoteCalls.get() > 0, "upstream must have been attempted before the breaker tripped");
        assertTrue(remoteCalls.get() < FAILURE_STORM, "OPEN-state calls must not reach upstream");
    }
}
