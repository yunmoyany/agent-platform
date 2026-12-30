package com.agent.platform.service;

import com.agent.platform.entity.AiKnowledgeBase;
import com.agent.platform.entity.AiDocument;
import com.agent.platform.entity.AiChunk;
import com.github.benmanes.caffeine.cache.Cache;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
 * Regression test for the per-bucket LRU eviction comparator race: the comparator used to read the
 * live volatile {@code lastAccessedAt}, which another thread's touch() could mutate mid-sort, raising
 * "Comparison method violates its general contract!" and aborting eviction so the bucket could exceed
 * {@code maxPerScope}. After the fix the sort operates on an immutable snapshot.
 *
 * Pure in-memory + Mockito; no real DashScope / MySQL / Qdrant.
 */
class SemanticCacheComparatorRaceTest {

    private static final Long USER = 1L;
    private static final List<Long> KB = List.of(1L);

    @BeforeAll
    static void initMybatisPlusCache() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiChunk.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiDocument.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiKnowledgeBase.class);
    }

    private static HybridSearchFusion.FusedHit hit(String content) {
        return new HybridSearchFusion.FusedHit(1L, 9L, "doc.txt", 0, content, 0.9, 0.02, "vector");
    }

    private static SemanticSearchCache newCache(int maxPerScope) {
        QwenEmbeddingService embedding = mock(QwenEmbeddingService.class);
        when(embedding.embedQuery(anyString())).thenReturn(List.of(1.0, 0.0, 0.0, 0.0));
        return new SemanticSearchCache(embedding, new SimpleMeterRegistry(), true,
                600L, 0.96d, 2000, maxPerScope, true);
    }

    @SuppressWarnings("unchecked")
    private static List<?> bucketEntries(SemanticSearchCache cache) throws Exception {
        Field f = SemanticSearchCache.class.getDeclaredField("cache");
        f.setAccessible(true);
        Cache<Object, List<?>> raw = (Cache<Object, List<?>>) f.get(cache);
        Map<Object, List<?>> map = raw.asMap();
        return map.values().iterator().next();
    }

    private static boolean containsQuery(List<?> bucket, String query) throws Exception {
        Field qf = bucket.get(0).getClass().getDeclaredField("normalizedQuery");
        qf.setAccessible(true);
        for (Object entry : bucket) {
            if (query.equals(qf.get(entry))) {
                return true;
            }
        }
        return false;
    }

    private static void setAccessedAt(Object entry, long value) throws Exception {
        Field la = entry.getClass().getDeclaredField("lastAccessedAt");
        la.setAccessible(true);
        la.setLong(entry, value);
    }

    @Test
    void lruEvictionPicksOldestAccessedEntry() throws Exception {
        int maxPerScope = 4;
        SemanticSearchCache cache = newCache(maxPerScope);

        List<String> seeded = List.of("q1", "q2", "q3", "q4");
        for (String q : seeded) {
            cache.put(USER, KB, q, 5, 0.35, "HYBRID_RERANK", List.of(hit(q)));
        }

        List<?> bucket = bucketEntries(cache);
        // Controlled access recency: q1 oldest, q4 newest.
        long[] accessed = {100L, 200L, 300L, 400L};
        Field qf = bucket.get(0).getClass().getDeclaredField("normalizedQuery");
        qf.setAccessible(true);
        for (Object entry : bucket) {
            String q = (String) qf.get(entry);
            int idx = seeded.indexOf(q);
            setAccessedAt(entry, accessed[idx]);
        }

        // New entry pushes the bucket over capacity; the oldest-accessed (q1) must be evicted.
        cache.put(USER, KB, "q5", 5, 0.35, "HYBRID_RERANK", List.of(hit("q5")));

        List<?> after = bucketEntries(cache);
        assertEquals(maxPerScope, after.size());
        assertTrue(!containsQuery(after, "q1"), "oldest-accessed q1 should have been evicted");
        assertTrue(containsQuery(after, "q2"));
        assertTrue(containsQuery(after, "q3"));
        assertTrue(containsQuery(after, "q4"));
        assertTrue(containsQuery(after, "q5"));
    }

    @Test
    void concurrentTouchAndPutKeepsBucketBounded() throws Exception {
        int maxPerScope = 16;
        SemanticSearchCache cache = newCache(maxPerScope);
        int seed = maxPerScope;
        List<String> seeded = new ArrayList<>();
        for (int i = 0; i < seed; i++) {
            String q = "seed-" + i;
            seeded.add(q);
            cache.put(USER, KB, q, 5, 0.35, "HYBRID_RERANK", List.of(hit(q)));
        }

        int threads = 20;
        int rounds = 400;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger errors = new AtomicInteger();

        for (int t = 0; t < threads; t++) {
            final int tid = t;
            pool.submit(() -> {
                ready.countDown();
                try {
                    start.await();
                    for (int r = 0; r < rounds; r++) {
                        if (tid % 2 == 0) {
                            // touch existing entries, mutating lastAccessedAt concurrently with puts
                            cache.lookup(USER, KB, seeded.get((tid + r) % seed), 5, 0.35, "HYBRID_RERANK");
                        } else {
                            cache.put(USER, KB, "fresh-" + tid + "-" + r, 5, 0.35, "HYBRID_RERANK",
                                    List.of(hit("fresh")));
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
        assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS), "workers hung");

        assertEquals(0, errors.get(), "concurrent eviction threw");
        List<?> bucket = bucketEntries(cache);
        assertTrue(bucket.size() <= maxPerScope,
                "bucket overflowed maxPerScope=" + maxPerScope + ", size=" + bucket.size());
    }
}
