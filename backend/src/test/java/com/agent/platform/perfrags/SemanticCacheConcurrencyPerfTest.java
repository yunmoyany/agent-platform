package com.agent.platform.perfrags;

import com.agent.platform.service.HybridSearchFusion;
import com.agent.platform.service.QwenEmbeddingService;
import com.agent.platform.service.SemanticSearchCache;
import com.github.benmanes.caffeine.cache.Cache;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Wave C perf test #2/#3: SemanticSearchCache high-concurrency read/write consistency, Micrometer
 * counter exactness under concurrency, and capacity upper-bound enforcement (Caffeine eviction).
 * Real Caffeine instance + SimpleMeterRegistry; embedding is a mocked deterministic vector. No real
 * network. Fixed random seed for reproducibility.
 */
class SemanticCacheConcurrencyPerfTest {

    private static final int THREADS = 100;
    private static final int OPS_PER_THREAD = 20;
    private static final long SEED = 42L;

    private static HybridSearchFusion.FusedHit hit(String content) {
        return new HybridSearchFusion.FusedHit(1L, 42L, "doc.md", 0, content, 0.8, 0.02, "vector");
    }

    private SemanticSearchCache newCache(QwenEmbeddingService embedding, SimpleMeterRegistry metrics,
                                         int maxEntries, int maxPerScope) {
        return new SemanticSearchCache(embedding, metrics, true, 600L, 0.96d, maxEntries, maxPerScope, true);
    }

    private QwenEmbeddingService deterministicEmbedding() {
        QwenEmbeddingService embedding = mock(QwenEmbeddingService.class);
        when(embedding.embedQuery(anyString())).thenAnswer(inv -> {
            String q = inv.getArgument(0, String.class);
            int h = Math.abs(q.hashCode()) % 4;
            List<Double> v = new ArrayList<>(4);
            for (int i = 0; i < 4; i++) {
                v.add(i == h ? 1.0 : 0.1);
            }
            return v;
        });
        return embedding;
    }

    /** Total cached entries (sum of bucket sizes) and per-bucket maximum, read via reflection. */
    @SuppressWarnings("unchecked")
    private static int[] bucketStats(SemanticSearchCache cache) throws Exception {
        Field f = SemanticSearchCache.class.getDeclaredField("cache");
        f.setAccessible(true);
        Cache<Object, List<?>> raw = (Cache<Object, List<?>>) f.get(cache);
        Map<Object, List<?>> map = raw.asMap();
        int total = 0;
        int maxBucket = 0;
        for (List<?> bucket : map.values()) {
            total += bucket.size();
            maxBucket = Math.max(maxBucket, bucket.size());
        }
        return new int[]{total, maxBucket};
    }

    @Test
    void concurrentReadWriteKeepsConsistentAndMetricsExact() throws Exception {
        QwenEmbeddingService embedding = deterministicEmbedding();
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();
        int maxEntries = 400;
        int maxPerScope = 16;
        SemanticSearchCache cache = newCache(embedding, metrics, maxEntries, maxPerScope);

        AtomicInteger lookups = new AtomicInteger();
        AtomicInteger errors = new AtomicInteger();
        CountDownLatch ready = new CountDownLatch(THREADS);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        ConcurrentHashMap<String, Boolean> seen = new ConcurrentHashMap<>();

        for (int t = 0; t < THREADS; t++) {
            final int tid = t;
            pool.submit(() -> {
                ready.countDown();
                try {
                    start.await();
                    Random rnd = new Random(SEED + tid);
                    for (int j = 0; j < OPS_PER_THREAD; j++) {
                        boolean lookup = rnd.nextInt(10) < 6; // 60% lookup, 40% put
                        boolean hot = rnd.nextInt(10) < 2;    // 20% hot, 80% cold
                        String query = hot ? "hot-" + rnd.nextInt(5) : "cold-" + tid + "-" + j;
                        seen.put(query, Boolean.TRUE);
                        if (lookup) {
                            lookups.incrementAndGet();
                            cache.lookup(1L, List.of(1L), query, 5, 0.35, "HYBRID_RERANK");
                        } else {
                            cache.put(1L, List.of(1L), query, 5, 0.35, "HYBRID_RERANK", List.of(hit(query)));
                        }
                    }
                } catch (Throwable e) {
                    errors.incrementAndGet();
                }
            });
        }

        assertTrue(ready.await(5, TimeUnit.SECONDS));
        start.countDown();
        pool.shutdown();
        boolean terminated = pool.awaitTermination(30, TimeUnit.SECONDS);
        if (!terminated) {
            dumpStacks();
        }
        assertTrue(terminated, "cache workers hung");
        pool.shutdownNow();

        assertEquals(0, errors.get(), "concurrent read/write threw");

        // Metrics: hit + miss + bypass must equal total lookup calls exactly (no lost increments).
        double hit = metrics.counter("agent.semantic.cache.requests", "result", "hit").count();
        double miss = metrics.counter("agent.semantic.cache.requests", "result", "miss").count();
        double bypass = metrics.counter("agent.semantic.cache.requests", "result", "bypass").count();
        assertEquals(lookups.get(), hit + miss + bypass, 1e-9, "counter totals do not match lookup calls");

        int[] stats = bucketStats(cache);
        System.err.println("[perf] concurrent lookups=" + lookups.get() + " hit=" + hit
                + " miss=" + miss + " bypass=" + bypass + " cachedEntries=" + stats[0]
                + " maxBucket=" + stats[1]);
        // Bound: total weight must not exceed maxEntries by more than one bucket's worth of slack;
        // per-bucket entries must respect maxPerScope.
        assertTrue(stats[0] <= maxEntries + maxPerScope, "total cached entries overflow: " + stats[0]);
        assertTrue(stats[1] <= maxPerScope, "per-bucket entries overflow: " + stats[1]);
    }

    private static void dumpStacks() {
        System.err.println("=== Thread dump at hang ===");
        for (Map.Entry<Thread, StackTraceElement[]> e : Thread.getAllStackTraces().entrySet()) {
            Thread t = e.getKey();
            if (!t.getName().startsWith("pool-")) continue;
            System.err.println("Thread " + t.getName() + " state=" + t.getState());
            for (StackTraceElement st : e.getValue()) {
                System.err.println("    at " + st);
            }
        }
    }

    @Test
    void capacityFloodRespectsMaxEntries() throws Exception {
        QwenEmbeddingService embedding = deterministicEmbedding();
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();
        int maxEntries = 200;
        int maxPerScope = 32;
        SemanticSearchCache cache = newCache(embedding, metrics, maxEntries, maxPerScope);

        int buckets = 20;
        int perBucket = 50; // 1000 unique keys, 5x maxEntries
        for (int b = 0; b < buckets; b++) {
            List<Long> kbScope = List.of((long) (b + 1));
            for (int j = 0; j < perBucket; j++) {
                cache.put(1L, kbScope, "flood-b" + b + "-q" + j, 5, 0.35, "HYBRID_RERANK",
                        List.of(hit("flood")));
            }
        }

        int[] stats = bucketStats(cache);
        System.err.println("[perf] flood seeded=1000 cachedEntries=" + stats[0] + " maxBucket=" + stats[1]);
        assertTrue(stats[0] <= maxEntries + maxPerScope, "total entries after flood: " + stats[0]);
        assertTrue(stats[1] <= maxPerScope, "per-bucket entries after flood: " + stats[1]);
    }
}
