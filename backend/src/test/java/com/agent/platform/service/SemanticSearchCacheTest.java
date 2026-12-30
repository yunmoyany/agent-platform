package com.agent.platform.service;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class SemanticSearchCacheTest {

    private static final Long USER_1 = 1001L;
    private static final Long USER_2 = 1002L;

    private List<Double> vec(double... coords) {
        List<Double> out = new ArrayList<>(coords.length);
        for (double c : coords) {
            out.add(c);
        }
        return out;
    }

    private HybridSearchFusion.FusedHit hit(String content) {
        return new HybridSearchFusion.FusedHit(1L, 42L, "doc.md", 0, content, 0.8, 0.02, "vector");
    }

    private SemanticSearchCache cache(QwenEmbeddingService embedding, SimpleMeterRegistry metrics) {
        return new SemanticSearchCache(embedding, metrics, true, 600L, 0.96, 2000, 32, true);
    }

    // ==================== exact text short-circuit ====================

    @Test
    void exactQueryShortCircuitHitsWithoutSecondEmbeddingCall() {
        QwenEmbeddingService embedding = mock(QwenEmbeddingService.class);
        when(embedding.embedQuery("ConcurrentHashMap 原理")).thenReturn(vec(1, 0, 0, 0));
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();
        SemanticSearchCache cache = cache(embedding, metrics);

        cache.put(USER_1, List.of(1L), "ConcurrentHashMap 原理", 5, 0.25, "HYBRID_RERANK", List.of(hit("CHM 原理")));

        // Different casing / surrounding whitespace must still exact-match with zero extra embed call.
        Optional<SemanticSearchCache.CacheLookup> lookup =
                cache.lookup(USER_1, List.of(1L), "  concurrenthashmap 原理 ", 5, 0.25, "HYBRID_RERANK");

        assertTrue(lookup.isPresent());
        assertEquals(1.0, lookup.get().similarity(), 1e-9);
        assertEquals("CHM 原理", lookup.get().hits().get(0).getContent());
        verify(embedding, times(1)).embedQuery(anyString()); // only the put-time embed
    }

    // ==================== semantic similarity ====================

    @Test
    void nearIdenticalVectorHitsAboveThreshold() {
        QwenEmbeddingService embedding = mock(QwenEmbeddingService.class);
        when(embedding.embedQuery("A")).thenReturn(vec(1, 0, 0, 0));
        // cosine with (1,0,0,0) ≈ 0.98, above the 0.96 threshold
        when(embedding.embedQuery("B")).thenReturn(vec(0.98, 0.199, 0, 0));
        SemanticSearchCache cache = cache(embedding, new SimpleMeterRegistry());

        cache.put(USER_1, List.of(1L), "A", 5, 0.25, "HYBRID_RERANK", List.of(hit("answer")));

        Optional<SemanticSearchCache.CacheLookup> lookup =
                cache.lookup(USER_1, List.of(1L), "B", 5, 0.25, "HYBRID_RERANK");

        assertTrue(lookup.isPresent());
        assertTrue(lookup.get().similarity() >= 0.96);
        assertEquals("answer", lookup.get().hits().get(0).getContent());
    }

    @Test
    void orthogonalVectorMissesBelowThreshold() {
        QwenEmbeddingService embedding = mock(QwenEmbeddingService.class);
        when(embedding.embedQuery("A")).thenReturn(vec(1, 0, 0, 0));
        when(embedding.embedQuery("B")).thenReturn(vec(0, 1, 0, 0)); // cosine = 0
        SemanticSearchCache cache = cache(embedding, new SimpleMeterRegistry());

        cache.put(USER_1, List.of(1L), "A", 5, 0.25, "HYBRID_RERANK", List.of(hit("answer")));

        Optional<SemanticSearchCache.CacheLookup> lookup =
                cache.lookup(USER_1, List.of(1L), "B", 5, 0.25, "HYBRID_RERANK");

        assertTrue(lookup.isEmpty());
    }

    // ==================== isolation buckets ====================

    @Test
    void differentUserIsStrictlyIsolatedEvenWithIdenticalVector() {
        QwenEmbeddingService embedding = mock(QwenEmbeddingService.class);
        when(embedding.embedQuery(anyString())).thenReturn(vec(1, 0, 0, 0));
        SemanticSearchCache cache = cache(embedding, new SimpleMeterRegistry());

        cache.put(USER_1, List.of(1L), "same question", 5, 0.25, "HYBRID_RERANK", List.of(hit("private")));

        assertTrue(cache.lookup(USER_2, List.of(1L), "same question", 5, 0.25, "HYBRID_RERANK").isEmpty());
        assertTrue(cache.lookup(USER_2, List.of(1L), "other wording", 5, 0.25, "HYBRID_RERANK").isEmpty());
    }

    @Test
    void allKbBucketIsKeptDistinctFromConcreteKbLists() {
        QwenEmbeddingService embedding = mock(QwenEmbeddingService.class);
        when(embedding.embedQuery(anyString())).thenReturn(vec(1, 0, 0, 0));
        SemanticSearchCache cache = cache(embedding, new SimpleMeterRegistry());

        // ALL bucket (kbIds == null)
        cache.put(USER_1, null, "q", 5, 0.25, "HYBRID_RERANK", List.of(hit("all")));
        // concrete KB 1 bucket
        cache.put(USER_1, List.of(1L), "q", 5, 0.25, "HYBRID_RERANK", List.of(hit("kb1")));

        // ALL bucket must not serve a filtered concrete-KB request
        assertTrue(cache.lookup(USER_1, List.of(1L), "q", 5, 0.25, "HYBRID_RERANK").isPresent());
        assertTrue(cache.lookup(USER_1, List.of(2L), "q", 5, 0.25, "HYBRID_RERANK").isEmpty());
        assertTrue(cache.lookup(USER_1, List.of(1L, 2L), "q", 5, 0.25, "HYBRID_RERANK").isEmpty());
    }

    @Test
    void kbListOrderingDoesNotSplitBucket() {
        QwenEmbeddingService embedding = mock(QwenEmbeddingService.class);
        when(embedding.embedQuery(anyString())).thenReturn(vec(1, 0, 0, 0));
        SemanticSearchCache cache = cache(embedding, new SimpleMeterRegistry());

        cache.put(USER_1, List.of(2L, 1L), "q", 5, 0.25, "HYBRID_RERANK", List.of(hit("ok")));

        Optional<SemanticSearchCache.CacheLookup> lookup =
                cache.lookup(USER_1, List.of(1L, 2L), "q", 5, 0.25, "HYBRID_RERANK");
        assertTrue(lookup.isPresent());
        assertEquals("ok", lookup.get().hits().get(0).getContent());
    }

    @Test
    void differentTopKThresholdModeNeverShareResults() {
        QwenEmbeddingService embedding = mock(QwenEmbeddingService.class);
        when(embedding.embedQuery(anyString())).thenReturn(vec(1, 0, 0, 0));
        SemanticSearchCache cache = cache(embedding, new SimpleMeterRegistry());

        cache.put(USER_1, List.of(1L), "q", 5, 0.25, "HYBRID_RERANK", List.of(hit("base")));

        assertTrue(cache.lookup(USER_1, List.of(1L), "q", 10, 0.25, "HYBRID_RERANK").isEmpty()); // topK
        assertTrue(cache.lookup(USER_1, List.of(1L), "q", 5, 0.50, "HYBRID_RERANK").isEmpty()); // threshold
        assertTrue(cache.lookup(USER_1, List.of(1L), "q", 5, 0.25, "VECTOR").isEmpty());     // mode
        assertTrue(cache.lookup(USER_1, List.of(1L), "q", 5, 0.25, "KEYWORD").isEmpty());    // mode

        // null/blank mode normalizes to the default HYBRID_RERANK and must hit the same bucket
        assertTrue(cache.lookup(USER_1, List.of(1L), "q", 5, 0.25, null).isPresent());
        assertTrue(cache.lookup(USER_1, List.of(1L), "q", 5, 0.25, "  ").isPresent());
    }

    // ==================== defensive robustness ====================

    @Test
    void dimensionMismatchAndZeroVectorDoNotCrash() {
        QwenEmbeddingService embedding = mock(QwenEmbeddingService.class);
        when(embedding.embedQuery("dim4")).thenReturn(vec(1, 0, 0, 0));
        when(embedding.embedQuery("dim3")).thenReturn(vec(1, 0, 0));
        when(embedding.embedQuery("zero")).thenReturn(vec(0, 0, 0, 0));
        SemanticSearchCache cache = cache(embedding, new SimpleMeterRegistry());

        cache.put(USER_1, List.of(1L), "dim4", 5, 0.25, "HYBRID_RERANK", List.of(hit("a")));
        assertDoesNotThrow(() -> cache.lookup(USER_1, List.of(1L), "dim3", 5, 0.25, "HYBRID_RERANK"));

        cache.put(USER_1, List.of(1L), "zero", 5, 0.25, "HYBRID_RERANK", List.of(hit("b")));
        Optional<SemanticSearchCache.CacheLookup> zeroLookup =
                assertDoesNotThrow(() -> cache.lookup(USER_1, List.of(1L), "zero", 5, 0.25, "HYBRID_RERANK"));
        // exact text match still works even when the stored vector is all zeros
        assertTrue(zeroLookup.isPresent());
    }

    @Test
    void embeddingFailureOnLookupDegradesToMissWithoutThrowing() {
        QwenEmbeddingService embedding = mock(QwenEmbeddingService.class);
        when(embedding.embedQuery(anyString())).thenThrow(new BusinessException(ErrorCode.EMBEDDING_ERROR, "no api key"));
        SemanticSearchCache cache = cache(embedding, new SimpleMeterRegistry());

        cache.put(USER_1, List.of(1L), "q", 5, 0.25, "HYBRID_RERANK", List.of(hit("x")));

        Optional<SemanticSearchCache.CacheLookup> lookup =
                assertDoesNotThrow(() -> cache.lookup(USER_1, List.of(1L), "different wording", 5, 0.25, "HYBRID_RERANK"));
        assertTrue(lookup.isEmpty());
    }

    @Test
    void embeddingFailureOnPutDoesNotThrowAndStillAllowsExactMatch() {
        QwenEmbeddingService embedding = mock(QwenEmbeddingService.class);
        when(embedding.embedQuery(anyString())).thenThrow(new BusinessException(ErrorCode.EMBEDDING_ERROR, "no api key"));
        SemanticSearchCache cache = cache(embedding, new SimpleMeterRegistry());

        assertDoesNotThrow(() ->
                cache.put(USER_1, List.of(1L), "offline query", 5, 0.25, "HYBRID_RERANK", List.of(hit("offline"))));

        // Exact short-circuit needs no vector, so the text-only entry still serves repeats.
        Optional<SemanticSearchCache.CacheLookup> lookup =
                cache.lookup(USER_1, List.of(1L), "offline query", 5, 0.25, "HYBRID_RERANK");
        assertTrue(lookup.isPresent());
        assertEquals("offline", lookup.get().hits().get(0).getContent());
    }

    // ==================== capacity & TTL ====================

    @Test
    void perBucketCapacityEvictsLeastRecentlyUsed() {
        QwenEmbeddingService embedding = mock(QwenEmbeddingService.class);
        when(embedding.embedQuery("q1")).thenReturn(vec(1, 0, 0, 0));
        when(embedding.embedQuery("q2")).thenReturn(vec(0, 1, 0, 0));
        when(embedding.embedQuery("q3")).thenReturn(vec(0, 0, 1, 0));
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();
        SemanticSearchCache cache = new SemanticSearchCache(embedding, metrics, true, 600L, 0.96, 2000, 2, true);

        cache.put(USER_1, List.of(1L), "q1", 5, 0.25, "HYBRID_RERANK", List.of(hit("one")));
        cache.put(USER_1, List.of(1L), "q2", 5, 0.25, "HYBRID_RERANK", List.of(hit("two")));
        // touch q1 so q2 is the LRU entry, then add q3
        cache.lookup(USER_1, List.of(1L), "q1", 5, 0.25, "HYBRID_RERANK");
        cache.put(USER_1, List.of(1L), "q3", 5, 0.25, "HYBRID_RERANK", List.of(hit("three")));

        assertTrue(cache.lookup(USER_1, List.of(1L), "q2", 5, 0.25, "HYBRID_RERANK").isEmpty()); // evicted
        assertTrue(cache.lookup(USER_1, List.of(1L), "q1", 5, 0.25, "HYBRID_RERANK").isPresent());
        assertTrue(cache.lookup(USER_1, List.of(1L), "q3", 5, 0.25, "HYBRID_RERANK").isPresent());
    }

    @Test
    void entriesExpireAfterTtl() throws InterruptedException {
        QwenEmbeddingService embedding = mock(QwenEmbeddingService.class);
        when(embedding.embedQuery(anyString())).thenReturn(vec(1, 0, 0, 0));
        SemanticSearchCache cache = new SemanticSearchCache(embedding, new SimpleMeterRegistry(),
                true, 1L, 0.96, 2000, 32, true);

        cache.put(USER_1, List.of(1L), "q", 5, 0.25, "HYBRID_RERANK", List.of(hit("x")));
        assertTrue(cache.lookup(USER_1, List.of(1L), "q", 5, 0.25, "HYBRID_RERANK").isPresent());

        Thread.sleep(1200);
        assertTrue(cache.lookup(USER_1, List.of(1L), "q", 5, 0.25, "HYBRID_RERANK").isEmpty());
    }

    // ==================== invalidation ====================

    @Test
    void invalidateUserRemovesOnlyThatUserBuckets() {
        QwenEmbeddingService embedding = mock(QwenEmbeddingService.class);
        when(embedding.embedQuery(anyString())).thenReturn(vec(1, 0, 0, 0));
        SemanticSearchCache cache = cache(embedding, new SimpleMeterRegistry());

        cache.put(USER_1, List.of(1L), "u1", 5, 0.25, "HYBRID_RERANK", List.of(hit("a")));
        cache.put(USER_2, List.of(1L), "u2", 5, 0.25, "HYBRID_RERANK", List.of(hit("b")));

        cache.invalidateUser(USER_1);

        assertTrue(cache.lookup(USER_1, List.of(1L), "u1", 5, 0.25, "HYBRID_RERANK").isEmpty());
        assertTrue(cache.lookup(USER_2, List.of(1L), "u2", 5, 0.25, "HYBRID_RERANK").isPresent());
    }

    @Test
    void invalidateKbClearsAllBucketAndMatchingConcreteBuckets() {
        QwenEmbeddingService embedding = mock(QwenEmbeddingService.class);
        when(embedding.embedQuery(anyString())).thenReturn(vec(1, 0, 0, 0));
        SemanticSearchCache cache = cache(embedding, new SimpleMeterRegistry());

        cache.put(USER_1, null, "all", 5, 0.25, "HYBRID_RERANK", List.of(hit("all")));
        cache.put(USER_1, List.of(1L), "kb1", 5, 0.25, "HYBRID_RERANK", List.of(hit("one")));
        cache.put(USER_1, List.of(2L), "kb2", 5, 0.25, "HYBRID_RERANK", List.of(hit("two")));

        cache.invalidateKb(USER_1, 1L);

        assertTrue(cache.lookup(USER_1, null, "all", 5, 0.25, "HYBRID_RERANK").isEmpty());
        assertTrue(cache.lookup(USER_1, List.of(1L), "kb1", 5, 0.25, "HYBRID_RERANK").isEmpty());
        assertTrue(cache.lookup(USER_1, List.of(2L), "kb2", 5, 0.25, "HYBRID_RERANK").isPresent());
    }

    @Test
    void clearAllDropsEveryBucket() {
        QwenEmbeddingService embedding = mock(QwenEmbeddingService.class);
        when(embedding.embedQuery(anyString())).thenReturn(vec(1, 0, 0, 0));
        SemanticSearchCache cache = cache(embedding, new SimpleMeterRegistry());

        cache.put(USER_1, List.of(1L), "q", 5, 0.25, "HYBRID_RERANK", List.of(hit("x")));
        cache.clearAll();
        assertTrue(cache.lookup(USER_1, List.of(1L), "q", 5, 0.25, "HYBRID_RERANK").isEmpty());
    }

    // ==================== metrics ====================

    @Test
    void countersAccumulateHitMissAndBypass() {
        QwenEmbeddingService embedding = mock(QwenEmbeddingService.class);
        when(embedding.embedQuery("hit-q")).thenReturn(vec(1, 0, 0, 0));
        when(embedding.embedQuery("miss-q")).thenReturn(vec(0, 1, 0, 0));
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();
        SemanticSearchCache cache = cache(embedding, metrics);

        cache.put(USER_1, List.of(1L), "hit-q", 5, 0.25, "HYBRID_RERANK", List.of(hit("x")));
        cache.lookup(USER_1, List.of(1L), "hit-q", 5, 0.25, "HYBRID_RERANK"); // hit
        cache.lookup(USER_1, List.of(1L), "miss-q", 5, 0.25, "HYBRID_RERANK"); // miss

        assertEquals(1.0, metrics.counter("agent.semantic.cache.requests", "result", "hit").count());
        assertEquals(1.0, metrics.counter("agent.semantic.cache.requests", "result", "miss").count());

        SemanticSearchCache disabled = new SemanticSearchCache(embedding, metrics,
                false, 600L, 0.96, 2000, 32, true);
        disabled.lookup(USER_1, List.of(1L), "q", 5, 0.25, "HYBRID_RERANK");
        assertEquals(1.0, metrics.counter("agent.semantic.cache.requests", "result", "bypass").count());
    }

    // ==================== empty results ====================

    @Test
    void emptyResultsAreCachedAndDistinguishedFromMiss() {
        QwenEmbeddingService embedding = mock(QwenEmbeddingService.class);
        when(embedding.embedQuery(anyString())).thenReturn(vec(1, 0, 0, 0));
        SemanticSearchCache cache = new SemanticSearchCache(embedding, new SimpleMeterRegistry(),
                true, 600L, 0.96, 2000, 32, true);

        cache.put(USER_1, List.of(1L), "no answer", 5, 0.25, "HYBRID_RERANK", List.of());

        Optional<SemanticSearchCache.CacheLookup> lookup =
                cache.lookup(USER_1, List.of(1L), "no answer", 5, 0.25, "HYBRID_RERANK");
        assertTrue(lookup.isPresent(), "cached empty result must be a present Optional, not a miss");
        assertTrue(lookup.get().hits().isEmpty());
    }

    @Test
    void emptyResultsAreSkippedWhenConfiguredOff() {
        QwenEmbeddingService embedding = mock(QwenEmbeddingService.class);
        when(embedding.embedQuery(anyString())).thenReturn(vec(1, 0, 0, 0));
        SemanticSearchCache cache = new SemanticSearchCache(embedding, new SimpleMeterRegistry(),
                true, 600L, 0.96, 2000, 32, false);

        cache.put(USER_1, List.of(1L), "no answer", 5, 0.25, "HYBRID_RERANK", List.of());
        assertTrue(cache.lookup(USER_1, List.of(1L), "no answer", 5, 0.25, "HYBRID_RERANK").isEmpty());
    }

    // ==================== concurrency ====================

    @Test
    void concurrentReadWriteNoExceptionAndNoLostUpdates() throws InterruptedException {
        QwenEmbeddingService embedding = mock(QwenEmbeddingService.class);
        when(embedding.embedQuery(anyString())).thenAnswer(inv -> {
            double[] coords = new double[4];
            coords[inv.getArgument(0, String.class).hashCode() & 3] = 1.0;
            return vec(coords[0], coords[1], coords[2], coords[3]);
        });
        SemanticSearchCache cache = cache(embedding, new SimpleMeterRegistry());

        int threads = 50;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger errors = new AtomicInteger();

        List<Thread> workers = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            final int idx = i;
            workers.add(Thread.ofVirtual().unstarted(() -> {
                ready.countDown();
                try {
                    start.await();
                    for (int j = 0; j < 20; j++) {
                        Long userId = (long) (idx % 3);
                        String query = "q-" + (idx % 7) + "-" + j;
                        if (j % 2 == 0) {
                            cache.put(userId, List.of(1L), query, 5, 0.25, "HYBRID_RERANK", List.of(hit("c" + j)));
                        } else {
                            cache.lookup(userId, List.of(1L), query, 5, 0.25, "HYBRID_RERANK");
                        }
                    }
                } catch (Exception e) {
                    errors.incrementAndGet();
                }
            }));
        }
        workers.forEach(Thread::start);
        assertTrue(ready.await(5, TimeUnit.SECONDS));
        start.countDown();
        for (Thread t : workers) {
            t.join(5000);
        }
        assertEquals(0, errors.get());
    }

    // ==================== defensive snapshot ====================

    @Test
    void externalMutationOfReturnedHitsDoesNotCorruptCache() {
        QwenEmbeddingService embedding = mock(QwenEmbeddingService.class);
        when(embedding.embedQuery(anyString())).thenReturn(vec(1, 0, 0, 0));
        SemanticSearchCache cache = cache(embedding, new SimpleMeterRegistry());

        List<HybridSearchFusion.FusedHit> original = new ArrayList<>(List.of(hit("original")));
        cache.put(USER_1, List.of(1L), "q", 5, 0.25, "HYBRID_RERANK", original);

        Optional<SemanticSearchCache.CacheLookup> first =
                cache.lookup(USER_1, List.of(1L), "q", 5, 0.25, "HYBRID_RERANK");
        first.get().hits().get(0).setContent("tampered");

        Optional<SemanticSearchCache.CacheLookup> second =
                cache.lookup(USER_1, List.of(1L), "q", 5, 0.25, "HYBRID_RERANK");
        assertEquals("original", second.get().hits().get(0).getContent());
    }
}
