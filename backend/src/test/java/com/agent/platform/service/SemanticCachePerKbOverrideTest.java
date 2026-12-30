package com.agent.platform.service;

import com.agent.platform.config.SemanticCacheProperties;
import com.agent.platform.config.SemanticCacheProperties.KbOverride;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Per-KB granular switch / TTL / threshold override tests for {@link SemanticSearchCache}.
 *
 * <p>Pure in-memory + Mockito; no DashScope / Redis / MySQL connection. Covers: default no-override
 * regression, single-KB disable bypass (read + write), per-KB short TTL expiry, stricter per-KB
 * similarity threshold, conservative multi-KB mixed rules, and Spring Boot relaxed Binder binding.
 */
class SemanticCachePerKbOverrideTest {

    private static final Long USER = 1L;

    private static HybridSearchFusion.FusedHit hit(String content) {
        return new HybridSearchFusion.FusedHit(1L, 9L, "doc.txt", 0, content, 0.9, 0.02, "vector");
    }

    private static List<Double> vec(double... v) {
        return java.util.Arrays.stream(v).boxed().toList();
    }

    private SemanticSearchCache cacheWith(SemanticCacheProperties properties, List<Double> vector) {
        QwenEmbeddingService embedding = mock(QwenEmbeddingService.class);
        when(embedding.embedQuery(anyString())).thenReturn(vector);
        return new SemanticSearchCache(embedding, new SimpleMeterRegistry(), properties);
    }

    private static KbOverride override(Boolean enabled, Long ttlSeconds, Double threshold) {
        KbOverride o = new KbOverride();
        o.setEnabled(enabled);
        o.setTtlSeconds(ttlSeconds);
        o.setSimilarityThreshold(threshold);
        return o;
    }

    private static SemanticCacheProperties properties(Map<Long, KbOverride> overrides) {
        SemanticCacheProperties p = new SemanticCacheProperties();
        p.setKbOverrides(new HashMap<>(overrides));
        return p;
    }

    // ==================== default regression ====================

    @Test
    void noOverrideKeepsGlobalBehaviorHitAndMiss() {
        SemanticSearchCache cache = cacheWith(properties(Map.of()), vec(1, 0, 0, 0));

        cache.put(USER, List.of(9L), "plain question", 5, 0.35, "HYBRID_RERANK", List.of(hit("A")));
        var lookup = cache.lookup(USER, List.of(9L), "plain question", 5, 0.35, "HYBRID_RERANK");

        assertTrue(lookup.isPresent());
        assertEquals("A", lookup.get().hits().get(0).getContent());
    }

    // ==================== single-KB disable ====================

    @Test
    void disabledKbBypassesLookupAndSuppressesWrite() {
        Map<Long, KbOverride> overrides = Map.of(101L, override(false, null, null));
        SemanticSearchCache cache = cacheWith(properties(overrides), vec(1, 0, 0, 0));

        // Put into the disabled KB must not store anything.
        cache.put(USER, List.of(101L), "disabled kb question", 5, 0.35, "VECTOR", List.of(hit("B")));
        var lookupDisabled = cache.lookup(USER, List.of(101L), "disabled kb question", 5, 0.35, "VECTOR");
        assertTrue(lookupDisabled.isEmpty());

        // A second lookup still misses: the suppressed write did not land in any bucket.
        assertTrue(cache.lookup(USER, List.of(101L), "disabled kb question", 5, 0.35, "VECTOR").isEmpty());

        // A non-disabled KB in the same cache is unaffected.
        cache.put(USER, List.of(99L), "enabled kb question", 5, 0.35, "VECTOR", List.of(hit("C")));
        assertTrue(cache.lookup(USER, List.of(99L), "enabled kb question", 5, 0.35, "VECTOR").isPresent());
    }

    // ==================== per-KB short TTL ====================

    @Test
    void perKbShortTtlExpiresWhileGlobalKbStaysWarm() throws InterruptedException {
        Map<Long, KbOverride> overrides = Map.of(102L, override(null, 1L, null));
        SemanticSearchCache cache = cacheWith(properties(overrides), vec(1, 0, 0, 0));

        cache.put(USER, List.of(102L), "short ttl question", 5, 0.35, "VECTOR", List.of(hit("D")));
        cache.put(USER, List.of(99L), "global ttl question", 5, 0.35, "VECTOR", List.of(hit("E")));

        // Global TTL control stays warm immediately.
        assertTrue(cache.lookup(USER, List.of(99L), "global ttl question", 5, 0.35, "VECTOR").isPresent());

        Thread.sleep(1_300L);

        // The override KB (1s TTL) expired; the global KB (600s) did not.
        assertTrue(cache.lookup(USER, List.of(102L), "short ttl question", 5, 0.35, "VECTOR").isEmpty());
        assertTrue(cache.lookup(USER, List.of(99L), "global ttl question", 5, 0.35, "VECTOR").isPresent());
    }

    // ==================== per-KB stricter threshold ====================

    @Test
    void stricterPerKbThresholdBlocksNearMatchThatGlobalThresholdWouldAllow() {
        QwenEmbeddingService embedding = mock(QwenEmbeddingService.class);
        when(embedding.embedQuery("store")).thenReturn(vec(1, 0, 0, 0));
        when(embedding.embedQuery("near")).thenReturn(vec(0.97, 0.2431, 0, 0)); // cosine ≈ 0.97

        Map<Long, KbOverride> overrides = Map.of(103L, override(null, null, 0.98));
        SemanticSearchCache strict = new SemanticSearchCache(embedding, new SimpleMeterRegistry(), properties(overrides));
        SemanticSearchCache global = new SemanticSearchCache(embedding, new SimpleMeterRegistry(), properties(Map.of()));

        strict.put(USER, List.of(103L), "store", 5, 0.35, "VECTOR", List.of(hit("F")));
        global.put(USER, List.of(103L), "store", 5, 0.35, "VECTOR", List.of(hit("G")));

        // cosine 0.97 < 0.98 (override) -> miss; 0.97 >= 0.96 (global) -> hit.
        assertTrue(strict.lookup(USER, List.of(103L), "near", 5, 0.35, "VECTOR").isEmpty());
        assertTrue(global.lookup(USER, List.of(103L), "near", 5, 0.35, "VECTOR").isPresent());
    }

    // ==================== multi-KB conservative rules ====================

    @Test
    void multiKbAnyDisabledBypassesWholeQuery() {
        Map<Long, KbOverride> overrides = Map.of(201L, override(false, null, null));
        SemanticSearchCache cache = cacheWith(properties(overrides), vec(1, 0, 0, 0));

        cache.put(USER, List.of(201L, 202L), "mixed disabled question", 5, 0.35, "VECTOR", List.of(hit("H")));
        var lookup = cache.lookup(USER, List.of(201L, 202L), "mixed disabled question", 5, 0.35, "VECTOR");

        assertTrue(lookup.isEmpty());
        // The unfiltered ALL bucket must not have been written either.
        assertTrue(cache.lookup(USER, List.of(), "mixed disabled question", 5, 0.35, "VECTOR").isEmpty());
    }

    @Test
    void multiKbTtlTakesMinimumAcrossOverrides() throws InterruptedException {
        Map<Long, KbOverride> overrides = Map.of(
                202L, override(null, 1L, null),
                203L, override(null, 5L, null));
        SemanticSearchCache cache = cacheWith(properties(overrides), vec(1, 0, 0, 0));

        cache.put(USER, List.of(202L, 203L), "mixed ttl question", 5, 0.35, "VECTOR", List.of(hit("I")));
        Thread.sleep(1_300L);

        // Minimum TTL (1s) wins: the shared bucket entry expired well before the 5s override.
        assertTrue(cache.lookup(USER, List.of(202L, 203L), "mixed ttl question", 5, 0.35, "VECTOR").isEmpty());
    }

    @Test
    void multiKbThresholdTakesStrictestMaximum() {
        QwenEmbeddingService embedding = mock(QwenEmbeddingService.class);
        when(embedding.embedQuery("store")).thenReturn(vec(1, 0, 0, 0));
        when(embedding.embedQuery("near")).thenReturn(vec(0.97, 0.2431, 0, 0)); // cosine ≈ 0.97

        // One KB loosens to 0.90, another tightens to 0.99; the strictest 0.99 must win.
        Map<Long, KbOverride> overrides = Map.of(
                301L, override(null, null, 0.90),
                302L, override(null, null, 0.99));
        SemanticSearchCache cache = new SemanticSearchCache(embedding, new SimpleMeterRegistry(), properties(overrides));

        cache.put(USER, List.of(301L, 302L), "store", 5, 0.35, "VECTOR", List.of(hit("J")));
        assertTrue(cache.lookup(USER, List.of(301L, 302L), "near", 5, 0.35, "VECTOR").isEmpty());
    }

    // ==================== Binder binding ====================

    @Test
    void springBootBinderBindsKbOverrideMapFromPropertySource() {
        MapConfigurationPropertySource source = new MapConfigurationPropertySource();
        source.put("app.semantic-cache.kb-overrides.101.enabled", "false");
        source.put("app.semantic-cache.kb-overrides.102.ttl-seconds", "30");
        source.put("app.semantic-cache.kb-overrides.103.similarity-threshold", "0.98");

        Binder binder = new Binder(source);

        SemanticCacheProperties props = binder.bind("app.semantic-cache", SemanticCacheProperties.class).get();

        assertNotNull(props.getKbOverrides());
        assertTrue(props.getKbOverrides().containsKey(101L));
        assertTrue(props.getKbOverrides().containsKey(102L));
        assertTrue(props.getKbOverrides().containsKey(103L));

        assertEquals(Boolean.FALSE, props.getKbOverrides().get(101L).getEnabled());
        assertEquals(30L, props.getKbOverrides().get(102L).getTtlSeconds());
        assertEquals(0.98, props.getKbOverrides().get(103L).getSimilarityThreshold(), 1e-9);

        // Unset override fields inherit the global defaults (null = inherit).
        assertNull(props.getKbOverrides().get(101L).getTtlSeconds());
        assertNull(props.getKbOverrides().get(101L).getSimilarityThreshold());
    }
}
