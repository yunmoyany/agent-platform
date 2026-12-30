package com.agent.platform.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;

/**
 * Configuration properties for the RAG semantic response cache.
 *
 * <p>Bound under prefix {@code app.semantic-cache}. Global defaults apply when a property is
 * absent; {@link #kbOverrides} allows per-knowledge-base tuning for individual KBs (switch off,
 * shorten TTL, tighten the similarity threshold) without affecting other tenants / KBs.</p>
 *
 * <p>Relaxed binding examples:</p>
 * <ul>
 *   <li>{@code app.semantic-cache.kb-overrides.101.enabled=false} — disable caching for KB 101</li>
 *   <li>{@code app.semantic-cache.kb-overrides.102.ttl-seconds=30} — 30s TTL for KB 102</li>
 *   <li>{@code app.semantic-cache.kb-overrides.103.similarity-threshold=0.98} — stricter match for KB 103</li>
 * </ul>
 */
@Component
@ConfigurationProperties(prefix = "app.semantic-cache")
public class SemanticCacheProperties {

    /** Master switch. When false every lookup is a bypass and nothing is written. */
    private boolean enabled = true;

    /** Global write-after-write expiry in seconds; per-KB overrides may shorten it. */
    private long ttlSeconds = 600L;

    /** Global cosine similarity hit threshold; per-KB overrides may raise it. */
    private double similarityThreshold = 0.96d;

    /** Total cached entries (weighted by bucket size), prevents unbounded OOM. */
    private int maxEntries = 2000;

    /** Maximum entries kept in a single isolation bucket before LRU eviction. */
    private int maxPerScope = 32;

    /** Whether empty (no-answer) results are cached; off keeps empty results out of the cache. */
    private boolean cacheEmptyResults = true;

    /**
     * Per-KB overrides keyed by KB id. A {@code null} field inside an override means "inherit the
     * global default". Empty map = identical behavior to the pre-override release.
     */
    private Map<Long, KbOverride> kbOverrides = new HashMap<>();

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public long getTtlSeconds() {
        return ttlSeconds;
    }

    public void setTtlSeconds(long ttlSeconds) {
        this.ttlSeconds = ttlSeconds;
    }

    public double getSimilarityThreshold() {
        return similarityThreshold;
    }

    public void setSimilarityThreshold(double similarityThreshold) {
        this.similarityThreshold = similarityThreshold;
    }

    public int getMaxEntries() {
        return maxEntries;
    }

    public void setMaxEntries(int maxEntries) {
        this.maxEntries = maxEntries;
    }

    public int getMaxPerScope() {
        return maxPerScope;
    }

    public void setMaxPerScope(int maxPerScope) {
        this.maxPerScope = maxPerScope;
    }

    public boolean isCacheEmptyResults() {
        return cacheEmptyResults;
    }

    public void setCacheEmptyResults(boolean cacheEmptyResults) {
        this.cacheEmptyResults = cacheEmptyResults;
    }

    public Map<Long, KbOverride> getKbOverrides() {
        return kbOverrides;
    }

    public void setKbOverrides(Map<Long, KbOverride> kbOverrides) {
        this.kbOverrides = kbOverrides == null ? new HashMap<>() : kbOverrides;
    }

    /**
     * Per-KB tuning entry. Every field is nullable: a {@code null} value inherits the corresponding
     * global setting, so an override can narrow down to only the properties it wants to change.
     */
    public static class KbOverride {

        /** When {@code false}, the whole query touching this KB bypasses the cache (read + write). */
        private Boolean enabled;

        /** Per-KB expiry in seconds; inherits global TTL when null. */
        private Long ttlSeconds;

        /** Per-KB cosine hit threshold; inherits global threshold when null. */
        private Double similarityThreshold;

        public Boolean getEnabled() {
            return enabled;
        }

        public void setEnabled(Boolean enabled) {
            this.enabled = enabled;
        }

        public Long getTtlSeconds() {
            return ttlSeconds;
        }

        public void setTtlSeconds(Long ttlSeconds) {
            this.ttlSeconds = ttlSeconds;
        }

        public Double getSimilarityThreshold() {
            return similarityThreshold;
        }

        public void setSimilarityThreshold(Double similarityThreshold) {
            this.similarityThreshold = similarityThreshold;
        }
    }
}
