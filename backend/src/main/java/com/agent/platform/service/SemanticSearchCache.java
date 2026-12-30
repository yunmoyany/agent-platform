package com.agent.platform.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/**
 * Semantic Response Cache for the RAG retrieval pipeline.
 *
 * <p>Cache that short-circuits repeated (or semantically equivalent) queries so the expensive
 * vector + lexical + rerank hybrid pipeline is not run twice for the same question within a TTL
 * window. It sits in front of {@link KnowledgeBaseService#search} and is fully defensive: any
 * embedding failure, null vector, dimension mismatch or internal error degrades to a plain miss
 * and must never break the main retrieval flow.
 *
 * <p><b>Isolation buckets (scope key)</b> — results are only shared inside the same bucket:
 * <ul>
 *   <li>{@code userId} — hard tenant isolation; two different users can never hit each other's
 *       cached entries even when the query text and vectors are identical.</li>
 *   <li>{@code kbIds} — sorted, de-duplicated list. {@code null} / empty means "all KBs" (ALL
 *       bucket) and is kept distinct from any concrete KB id list.</li>
 *   <li>{@code topK} / {@code scoreThreshold} / {@code mode} — different retrieval parameters
 *       never share results.</li>
 * </ul>
 *
 * <p><b>Match order</b>: exact text short-circuit (trim + lower-case, zero embedding call) →
 * cosine similarity against stored query vectors; the best match above
 * {@code similarity-threshold} wins.
 *
 * <p><b>Safety boundary</b>: cached {@link HybridSearchFusion.FusedHit} objects are stored as
 * defensive copies; original RRF / display scores are preserved untouched (the cache similarity
 * score is kept separate and never written back into the hits).
 *
 * <p>Configuration keys (all optional, defaults apply when absent from {@code application.yml}):
 * <ul>
 *   <li>{@code app.semantic-cache.enabled} — default {@code true}</li>
 *   <li>{@code app.semantic-cache.ttl-seconds} — default {@code 600}</li>
 *   <li>{@code app.semantic-cache.similarity-threshold} — default {@code 0.96}</li>
 *   <li>{@code app.semantic-cache.max-entries} — default {@code 2000} (total cached query vectors)</li>
 *   <li>{@code app.semantic-cache.max-per-scope} — default {@code 32} entries per isolation bucket</li>
 *   <li>{@code app.semantic-cache.cache-empty-results} — default {@code true}</li>
 * </ul>
 */
@Slf4j
@Component
public class SemanticSearchCache {

    private final QwenEmbeddingService embeddingService;
    private final MeterRegistry meterRegistry;
    private final boolean enabled;
    private final double similarityThreshold;
    private final boolean cacheEmptyResults;
    private final int maxEntries;
    private final int maxPerScope;

    private final Cache<ScopeKey, List<SemanticEntry>> cache;

    public SemanticSearchCache(QwenEmbeddingService embeddingService,
                               @Autowired(required = false) MeterRegistry meterRegistry,
                               @Value("${app.semantic-cache.enabled:true}") boolean enabled,
                               @Value("${app.semantic-cache.ttl-seconds:600}") long ttlSeconds,
                               @Value("${app.semantic-cache.similarity-threshold:0.96}") double similarityThreshold,
                               @Value("${app.semantic-cache.max-entries:2000}") int maxEntries,
                               @Value("${app.semantic-cache.max-per-scope:32}") int maxPerScope,
                               @Value("${app.semantic-cache.cache-empty-results:true}") boolean cacheEmptyResults) {
        this.embeddingService = embeddingService;
        this.meterRegistry = meterRegistry != null ? meterRegistry : new SimpleMeterRegistry();
        this.enabled = enabled;
        this.similarityThreshold = similarityThreshold;
        this.cacheEmptyResults = cacheEmptyResults;
        this.maxEntries = Math.max(1, maxEntries);
        this.maxPerScope = Math.max(1, maxPerScope);
        long ttl = Math.max(1, ttlSeconds);
        this.cache = Caffeine.newBuilder()
                .maximumWeight(this.maxEntries)
                .weigher((ScopeKey key, List<SemanticEntry> bucket) -> bucket.size())
                .expireAfterWrite(Duration.ofSeconds(ttl))
                .build();
    }

    /**
     * Cache lookup result. {@code hits} is a defensive snapshot; {@code similarity} is the
     * cosine score against the stored query (1.0 for exact text match); {@code cachedQuery} is
     * the original query text stored in the matched entry (diagnostics / logging only).
     */
    public record CacheLookup(List<HybridSearchFusion.FusedHit> hits, double similarity, String cachedQuery) {
    }

    /**
     * Try to serve a cached result for the retrieval request.
     *
     * @return {@link Optional#empty()} on miss / bypass (call the real pipeline); otherwise a
     *         {@link CacheLookup} with a defensive snapshot of the cached hits.
     */
    public Optional<CacheLookup> lookup(Long userId, List<Long> kbIds, String query,
                                         int topK, double scoreThreshold, String mode) {
        if (!enabled) {
            record("bypass");
            return Optional.empty();
        }
        if (userId == null || query == null || query.isBlank()) {
            record("bypass");
            return Optional.empty();
        }

        ScopeKey key = ScopeKey.of(userId, kbIds, topK, scoreThreshold, mode);
        List<SemanticEntry> bucket = cache.getIfPresent(key);
        if (bucket == null || bucket.isEmpty()) {
            record("miss");
            return Optional.empty();
        }

        String normalized = normalize(query);

        // 1. Exact text short-circuit: no embedding call at all.
        for (SemanticEntry entry : bucket) {
            if (entry.normalizedQuery.equals(normalized)) {
                touch(entry);
                record("hit");
                return Optional.of(new CacheLookup(snapshot(entry.hits), 1.0, entry.rawQuery));
            }
        }

        // 2. Semantic match against stored query vectors. Any embedding failure => miss, never throw.
        float[] queryVector;
        try {
            queryVector = toFloatArray(embeddingService.embedQuery(query));
        } catch (Exception ex) {
            log.debug("Semantic cache lookup skipped, embedding failed (treated as miss): {}", ex.getMessage());
            record("miss");
            return Optional.empty();
        }

        SemanticEntry best = null;
        double bestSimilarity = -1.0;
        for (SemanticEntry entry : bucket) {
            double sim = cosine(queryVector, entry.vector);
            if (sim > bestSimilarity) {
                bestSimilarity = sim;
                best = entry;
            }
        }

        if (best != null && bestSimilarity >= similarityThreshold) {
            touch(best);
            record("hit");
            return Optional.of(new CacheLookup(snapshot(best.hits), bestSimilarity, best.rawQuery));
        }

        record("miss");
        return Optional.empty();
    }

    /**
     * Store a retrieval result in the cache. Silently degrades: embedding failure still leaves a
     * text-only entry (exact match only); any other internal failure logs and returns without
     * throwing, so the caller's pipeline result is never affected.
     */
    public void put(Long userId, List<Long> kbIds, String query, int topK, double scoreThreshold, String mode,
                    List<HybridSearchFusion.FusedHit> hits) {
        if (!enabled || userId == null || query == null || query.isBlank()) {
            return;
        }
        List<HybridSearchFusion.FusedHit> snapshot = snapshot(hits);
        if (!cacheEmptyResults && snapshot.isEmpty()) {
            return;
        }

        float[] vector = null;
        try {
            vector = toFloatArray(embeddingService.embedQuery(query));
        } catch (Exception ex) {
            log.debug("Semantic cache embed skipped on put (text-only entry): {}", ex.getMessage());
        }

        ScopeKey key = ScopeKey.of(userId, kbIds, topK, scoreThreshold, mode);
        SemanticEntry entry = new SemanticEntry(normalize(query), query.trim(), vector, snapshot,
                System.nanoTime());

        try {
            cache.asMap().compute(key, (k, oldBucket) -> {
                List<SemanticEntry> list = new ArrayList<>(oldBucket == null ? List.of() : oldBucket);
                list.removeIf(e -> e.normalizedQuery.equals(entry.normalizedQuery));
                list.add(entry);
                // Per-bucket LRU eviction: drop the least recently touched entry when over capacity.
                // Total ordering: lastAccessedAt -> writtenAt -> normalizedQuery (deterministic tie-break).
                while (list.size() > maxPerScope) {
                    list.sort(Comparator.comparingLong((SemanticEntry e) -> e.lastAccessedAt)
                            .thenComparingLong(e -> e.writtenAt)
                            .thenComparing(e -> e.normalizedQuery));
                    list.remove(0);
                }
                return List.copyOf(list);
            });
        } catch (Exception ex) {
            log.warn("Semantic cache put failed silently (cache degraded): {}", ex.getMessage());
        }
    }

    /** Remove every bucket belonging to the given user. */
    public void invalidateUser(Long userId) {
        if (userId == null) {
            return;
        }
        cache.asMap().keySet().removeIf(key -> userId.equals(key.userId()));
    }

    /**
     * Remove buckets that may contain results for the given KB: the user's ALL (unfiltered)
     * bucket and any concrete list containing that KB id. Called after document upload / delete /
     * retry so stale chunks are never served from cache.
     */
    public void invalidateKb(Long userId, Long kbId) {
        if (userId == null || kbId == null) {
            return;
        }
        cache.asMap().keySet().removeIf(key -> userId.equals(key.userId())
                && (key.kbIds().isEmpty() || key.kbIds().contains(kbId)));
    }

    /** Drop the entire cache. */
    public void clearAll() {
        cache.invalidateAll();
    }

    // ==================== internals ====================

    private static String normalize(String query) {
        return query.trim().toLowerCase(Locale.ROOT);
    }

    private static float[] toFloatArray(List<Double> vector) {
        if (vector == null || vector.isEmpty()) {
            return null;
        }
        float[] out = new float[vector.size()];
        for (int i = 0; i < vector.size(); i++) {
            Double v = vector.get(i);
            out[i] = v == null ? 0.0f : v.floatValue();
        }
        return out;
    }

    /**
     * Cosine similarity. Returns 0 safely for null vectors, dimension mismatch, or all-zero
     * vectors (never throws).
     */
    private static double cosine(float[] a, float[] b) {
        if (a == null || b == null || a.length != b.length) {
            return 0.0;
        }
        double dot = 0.0;
        double normA = 0.0;
        double normB = 0.0;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
            normA += a[i] * a[i];
            normB += b[i] * b[i];
        }
        if (normA == 0.0 || normB == 0.0) {
            return 0.0;
        }
        return dot / (Math.sqrt(normA) * Math.sqrt(normB));
    }

    private static List<HybridSearchFusion.FusedHit> snapshot(List<HybridSearchFusion.FusedHit> hits) {
        if (hits == null || hits.isEmpty()) {
            return List.of();
        }
        List<HybridSearchFusion.FusedHit> copy = new ArrayList<>(hits.size());
        for (HybridSearchFusion.FusedHit h : hits) {
            copy.add(new HybridSearchFusion.FusedHit(
                    h.getDocId(), h.getKbId(), h.getFilename(), h.getChunkIndex(),
                    h.getContent(), h.getScore(), h.getRrfScore(), h.getSource()));
        }
        return List.copyOf(copy);
    }

    private static void touch(SemanticEntry entry) {
        entry.lastAccessedAt = System.nanoTime();
    }

    private void record(String result) {
        meterRegistry.counter("agent.semantic.cache.requests", "result", result).increment();
    }

    /**
     * Isolation bucket key. {@code kbIds} is an empty list for the "all KBs" (unfiltered) scope;
     * concrete lists are sorted and de-duplicated so ordering of the incoming list cannot split
     * the bucket.
     */
    private record ScopeKey(Long userId, List<Long> kbIds, int topK, double threshold, String mode) {
        static ScopeKey of(Long userId, List<Long> kbIds, int topK, double threshold, String mode) {
            List<Long> ids;
            if (kbIds == null || kbIds.isEmpty()) {
                ids = List.of();
            } else {
                ids = kbIds.stream().filter(Objects::nonNull).distinct().sorted().toList();
            }
            String normalizedMode = (mode == null || mode.isBlank()) ? "HYBRID_RERANK" : mode.trim().toUpperCase(Locale.ROOT);
            double normalizedThreshold = Math.round(threshold * 10000.0) / 10000.0;
            return new ScopeKey(userId, ids, topK, normalizedThreshold, normalizedMode);
        }
    }

    private static final class SemanticEntry {
        final String normalizedQuery;
        final String rawQuery;
        final float[] vector;
        final List<HybridSearchFusion.FusedHit> hits;
        final long writtenAt;
        volatile long lastAccessedAt;

        SemanticEntry(String normalizedQuery, String rawQuery, float[] vector,
                      List<HybridSearchFusion.FusedHit> hits, long writtenAt) {
            this.normalizedQuery = normalizedQuery;
            this.rawQuery = rawQuery;
            this.vector = vector;
            this.hits = hits;
            this.writtenAt = writtenAt;
            this.lastAccessedAt = writtenAt;
        }
    }
}
