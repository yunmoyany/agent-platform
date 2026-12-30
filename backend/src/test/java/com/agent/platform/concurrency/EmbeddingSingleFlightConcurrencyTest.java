package com.agent.platform.concurrency;

import com.agent.platform.service.QwenEmbeddingService;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Concurrency correctness tests for the embedding pipeline's L1 Caffeine + L2 Redis two-level
 * cache and Single-Flight coalescing ({@code inFlight} map) in {@link QwenEmbeddingService}.
 *
 * <p>Goals:
 * <ul>
 *   <li>50 concurrent cold misses on the <b>same</b> text must coalesce into exactly ONE upstream
 *       call, and every thread must receive the identical non-empty vector.</li>
 *   <li>100 concurrent requests on <b>distinct</b> texts must not cross-contaminate vectors
 *       (one vector per text, no index mixing), each distinct text hits upstream exactly once.</li>
 * </ul>
 *
 * <p>All pressure runs use a {@link CyclicBarrier} for simultaneous release and futures collected
 * through {@link Future#get(long, TimeUnit)}; the pool is always {@code shutdownNow()}.
 */
@Timeout(30)
class EmbeddingSingleFlightConcurrencyTest {

    private static final int CONCURRENCY_SAME = 50;
    private static final int CONCURRENCY_DISTINCT = 100;
    private static final long UPSTREAM_SLEEP_MS = 200L;

    @AfterEach
    void clearHolder() {
        // no-op placeholder: keep thread-local hygiene in case later tests touch it
    }

    private StringRedisTemplate mockRedisMiss() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> valOps = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valOps);
        when(valOps.get(anyString())).thenReturn(null); // L2 always cold in these tests
        return redis;
    }

    /**
     * 50 threads race to embed the same cold text against a ~200ms slow downstream.
     * Single-Flight must guarantee exactly one real remote call; the other 49 wait on the shared
     * in-flight future and must observe the exact same vector object/value.
     */
    @Test
    void sameTextColdMissesCoalesceIntoExactlyOneUpstreamCall() throws Exception {
        AtomicInteger upstreamCalls = new AtomicInteger(0);
        List<Double> expected = List.of(0.11, 0.22, 0.33, 0.44, 0.55);

        QwenEmbeddingService service = new QwenEmbeddingService(
                mockRedisMiss(), new ObjectMapper(), null, new SimpleMeterRegistry()) {
            @Override
            protected List<List<Double>> callRemoteEmbeddingApi(List<String> sub) {
                upstreamCalls.incrementAndGet();
                try {
                    Thread.sleep(UPSTREAM_SLEEP_MS); // simulate DashScope network RTT
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return List.of(new ArrayList<>(expected));
            }
        };

        ExecutorService pool = Executors.newFixedThreadPool(CONCURRENCY_SAME);
        CyclicBarrier barrier = new CyclicBarrier(CONCURRENCY_SAME);
        List<Future<List<Double>>> futures = new ArrayList<>();

        try {
            for (int i = 0; i < CONCURRENCY_SAME; i++) {
                futures.add(pool.submit(() -> {
                    barrier.await(); // release all threads together to maximize stampede
                    return service.embedQuery("single-flight-stampede-target-text");
                }));
            }

            List<List<Double>> results = new ArrayList<>();
            for (Future<List<Double>> f : futures) {
                results.add(f.get(10, TimeUnit.SECONDS));
            }

            // Every caller got a non-empty, identical vector.
            for (List<Double> vec : results) {
                assertNotNull(vec, "vector must not be null");
                assertFalse(vec.isEmpty(), "vector must not be empty");
                assertEquals(expected, vec, "coalesced callers must observe the same vector");
            }
            assertEquals(CONCURRENCY_SAME, results.size());
        } finally {
            pool.shutdownNow();
        }

        // Stampede protection: 50 concurrent cold misses -> exactly 1 upstream API call.
        assertEquals(1, upstreamCalls.get(),
                "Single-Flight coalescing must produce exactly one remote call, got " + upstreamCalls.get());
    }

    /**
     * 100 concurrent requests for 100 different texts: no coalescing across keys, but each
     * returned vector must map 1:1 to its own text (no cross-index contamination), and each
     * distinct text must reach upstream exactly once.
     */
    @Test
    void distinctTextsReturnCorrespondingVectorsWithoutCrossContamination() throws Exception {
        AtomicInteger upstreamCalls = new AtomicInteger(0);
        Map<String, List<Double>> expectedByText = new HashMap<>();
        List<String> texts = new ArrayList<>();
        for (int i = 0; i < CONCURRENCY_DISTINCT; i++) {
            String text = "concurrency-distinct-text-" + i;
            texts.add(text);
            expectedByText.put(text, List.of(0.013 + i * 0.001, 0.5, 0.25));
        }

        QwenEmbeddingService service = new QwenEmbeddingService(
                mockRedisMiss(), new ObjectMapper(), null, new SimpleMeterRegistry()) {
            @Override
            protected List<List<Double>> callRemoteEmbeddingApi(List<String> sub) {
                upstreamCalls.incrementAndGet();
                // Deterministic per-text marker so any index swap / cross-contamination is detectable.
                List<List<Double>> out = new ArrayList<>();
                for (String t : sub) {
                    out.add(new ArrayList<>(expectedByText.get(t)));
                }
                return out;
            }
        };

        ExecutorService pool = Executors.newFixedThreadPool(CONCURRENCY_DISTINCT);
        CyclicBarrier barrier = new CyclicBarrier(CONCURRENCY_DISTINCT);
        Map<String, List<Double>> resultsByText = java.util.Collections.synchronizedMap(new HashMap<>());
        List<Future<Void>> futures = new ArrayList<>();

        try {
            for (String text : texts) {
                futures.add(pool.submit(() -> {
                    barrier.await();
                    List<Double> vec = service.embedQuery(text);
                    resultsByText.put(text, vec);
                    return null;
                }));
            }
            for (Future<Void> f : futures) {
                f.get(10, TimeUnit.SECONDS);
            }

            assertEquals(CONCURRENCY_DISTINCT, resultsByText.size(),
                    "every distinct text must produce exactly one result entry");
            for (String text : texts) {
                List<Double> vec = resultsByText.get(text);
                assertNotNull(vec, "missing vector for " + text);
                assertEquals(expectedByText.get(text), vec,
                        "vector for " + text + " was contaminated by another text");
            }
            // No two distinct texts may share an identical marker vector.
            long distinctMarkers = resultsByText.values().stream()
                    .map(v -> v.get(0))
                    .distinct()
                    .count();
            assertEquals(CONCURRENCY_DISTINCT, distinctMarkers,
                    "marker vectors must be unique per text; index mixing detected");
        } finally {
            pool.shutdownNow();
        }

        assertEquals(CONCURRENCY_DISTINCT, upstreamCalls.get(),
                "each distinct cold text must hit upstream exactly once, got " + upstreamCalls.get());
    }
}
