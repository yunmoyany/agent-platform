package com.agent.platform.redteam2;

import com.agent.platform.service.HybridSearchFusion;
import com.agent.platform.service.QwenEmbeddingService;
import com.agent.platform.service.SemanticSearchCache;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * Red-team wave 2: semantic cache isolation-bucket and invalidation adversarial cases.
 *
 * <p>Verifies tenant isolation (userId first dimension), bucket separation between
 * ALL / concrete KB / subset / superset kbIds, and that invalidateKb evicts both the
 * ALL bucket and every concrete bucket containing that KB id (including multi-KB buckets).
 */
class SemanticCacheRedteamTest {

    private static final Long USER_A = 2001L;
    private static final Long USER_B = 2002L;

    private List<Double> vec(double... coords) {
        List<Double> out = new ArrayList<>(coords.length);
        for (double c : coords) out.add(c);
        return out;
    }

    private HybridSearchFusion.FusedHit hit(String content) {
        return new HybridSearchFusion.FusedHit(1L, 42L, "doc.md", 0, content, 0.8, 0.02, "vector");
    }

    private SemanticSearchCache cache() {
        QwenEmbeddingService embedding = mock(QwenEmbeddingService.class);
        when(embedding.embedQuery(anyString())).thenReturn(vec(1, 0, 0, 0));
        return new SemanticSearchCache(embedding, new SimpleMeterRegistry(),
                true, 600L, 0.96, 2000, 32, true);
    }

    // ==================== Tenant isolation ====================

    @Test
    void identicalQueryKbIdsAndModeDoesNotCrossUsers() {
        SemanticSearchCache cache = cache();

        cache.put(USER_A, List.of(1L), "same question", 5, 0.25, "HYBRID_RERANK",
                List.of(hit("private-A")));

        assertTrue(cache.lookup(USER_B, List.of(1L), "same question", 5, 0.25, "HYBRID_RERANK").isEmpty());
        // Same user, same bucket must still hit.
        Optional<SemanticSearchCache.CacheLookup> own =
                cache.lookup(USER_A, List.of(1L), "same question", 5, 0.25, "HYBRID_RERANK");
        assertTrue(own.isPresent());
        assertEquals("private-A", own.get().hits().get(0).getContent());
    }

    // ==================== Bucket isolation: ALL vs concrete vs subset/superset ====================

    @Test
    void concreteKbBucketDoesNotLeakIntoAllOrSupersetBucket() {
        SemanticSearchCache cache = cache();

        // Result scoped to KB 1 only.
        cache.put(USER_A, List.of(1L), "q", 5, 0.25, "HYBRID_RERANK", List.of(hit("kb1-only")));

        // ALL query (null/empty kbIds) must not serve a KB-1-filtered result.
        assertTrue(cache.lookup(USER_A, null, "q", 5, 0.25, "HYBRID_RERANK").isEmpty());
        // Superset [1,2] must not serve the KB-1-only result.
        assertTrue(cache.lookup(USER_A, List.of(1L, 2L), "q", 5, 0.25, "HYBRID_RERANK").isEmpty());
        // Subset [1] itself hits.
        Optional<SemanticSearchCache.CacheLookup> hit =
                cache.lookup(USER_A, List.of(1L), "q", 5, 0.25, "HYBRID_RERANK");
        assertTrue(hit.isPresent());
        assertEquals("kb1-only", hit.get().hits().get(0).getContent());
    }

    @Test
    void supersetBucketDoesNotLeakIntoSubsetBucket() {
        SemanticSearchCache cache = cache();

        // Result scoped to multi-KB [1,2].
        cache.put(USER_A, List.of(1L, 2L), "q", 5, 0.25, "HYBRID_RERANK", List.of(hit("kb12-only")));

        // Subset [1] must not return the multi-KB result.
        assertTrue(cache.lookup(USER_A, List.of(1L), "q", 5, 0.25, "HYBRID_RERANK").isEmpty());
        // Multi-KB bucket itself hits.
        Optional<SemanticSearchCache.CacheLookup> hit =
                cache.lookup(USER_A, List.of(1L, 2L), "q", 5, 0.25, "HYBRID_RERANK");
        assertTrue(hit.isPresent());
        assertEquals("kb12-only", hit.get().hits().get(0).getContent());
    }

    @Test
    void reorderedKbListNormalizesToSameBucket() {
        SemanticSearchCache cache = cache();

        cache.put(USER_A, List.of(2L, 1L), "q", 5, 0.25, "HYBRID_RERANK", List.of(hit("ordered")));

        Optional<SemanticSearchCache.CacheLookup> hit =
                cache.lookup(USER_A, List.of(1L, 2L), "q", 5, 0.25, "HYBRID_RERANK");
        assertTrue(hit.isPresent());
        assertEquals("ordered", hit.get().hits().get(0).getContent());
    }

    // ==================== Invalidation ====================

    @Test
    void invalidateKbEvictsAllBucketAndEveryBucketContainingIt() {
        SemanticSearchCache cache = cache();

        // ALL bucket
        cache.put(USER_A, null, "all", 5, 0.25, "HYBRID_RERANK", List.of(hit("all")));
        // KB 1 concrete bucket
        cache.put(USER_A, List.of(1L), "kb1", 5, 0.25, "HYBRID_RERANK", List.of(hit("one")));
        // Multi-KB [1,2] bucket containing KB 1
        cache.put(USER_A, List.of(1L, 2L), "kb12", 5, 0.25, "HYBRID_RERANK", List.of(hit("one-two")));
        // KB 2 bucket must survive
        cache.put(USER_A, List.of(2L), "kb2", 5, 0.25, "HYBRID_RERANK", List.of(hit("two")));

        cache.invalidateKb(USER_A, 1L);

        // Evicted: ALL, [1], [1,2]
        assertTrue(cache.lookup(USER_A, null, "all", 5, 0.25, "HYBRID_RERANK").isEmpty());
        assertTrue(cache.lookup(USER_A, List.of(1L), "kb1", 5, 0.25, "HYBRID_RERANK").isEmpty());
        assertTrue(cache.lookup(USER_A, List.of(1L, 2L), "kb12", 5, 0.25, "HYBRID_RERANK").isEmpty());
        // Survived: KB 2
        Optional<SemanticSearchCache.CacheLookup> kept =
                cache.lookup(USER_A, List.of(2L), "kb2", 5, 0.25, "HYBRID_RERANK");
        assertTrue(kept.isPresent());
        assertEquals("two", kept.get().hits().get(0).getContent());
    }

    @Test
    void invalidateKbIsScopedToUserAndDoesNotTouchOtherTenant() {
        SemanticSearchCache cache = cache();

        cache.put(USER_A, List.of(1L), "a", 5, 0.25, "HYBRID_RERANK", List.of(hit("A")));
        cache.put(USER_B, List.of(1L), "b", 5, 0.25, "HYBRID_RERANK", List.of(hit("B")));

        cache.invalidateKb(USER_A, 1L);

        assertTrue(cache.lookup(USER_A, List.of(1L), "a", 5, 0.25, "HYBRID_RERANK").isEmpty());
        Optional<SemanticSearchCache.CacheLookup> b =
                cache.lookup(USER_B, List.of(1L), "b", 5, 0.25, "HYBRID_RERANK");
        assertTrue(b.isPresent());
        assertEquals("B", b.get().hits().get(0).getContent());
    }
}
