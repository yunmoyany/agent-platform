package com.agent.platform.service;

import lombok.AllArgsConstructor;
import lombok.Data;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * Reciprocal Rank Fusion (RRF) combining Dense Vector Search (Qdrant) and Lexical Keyword Search (MySQL).
 * RRF score = sum( weight / (k + rank) ), k = 60.
 */
@Component
public class HybridSearchFusion {

    private static final double RRF_K = 60.0;

    public List<FusedHit> fuse(List<RankedItem> vectorHits, List<RankedItem> lexicalHits, int topK) {
        Map<String, Accumulator> map = new LinkedHashMap<>();

        for (int i = 0; i < vectorHits.size(); i++) {
            RankedItem item = vectorHits.get(i);
            double rrf = 0.7 / (RRF_K + i + 1);
            Accumulator acc = map.computeIfAbsent(item.getKey(), k -> new Accumulator(item));
            acc.rrfScore += rrf;
            acc.vectorScore = item.getScore();
            acc.matchSources.add("vector");
        }

        for (int i = 0; i < lexicalHits.size(); i++) {
            RankedItem item = lexicalHits.get(i);
            double rrf = 0.3 / (RRF_K + i + 1);
            Accumulator acc = map.computeIfAbsent(item.getKey(), k -> new Accumulator(item));
            acc.rrfScore += rrf;
            acc.lexicalScore = item.getScore();
            acc.matchSources.add("keyword");
        }

        return map.values().stream()
                .sorted(Comparator.comparingDouble((Accumulator a) -> a.rrfScore).reversed())
                .limit(Math.max(1, topK))
                .map(a -> {
                    // Display relevance score normalized to [0, 1] favoring dense cosine when present.
                    // Branch on the actual matched channel (not score sign, since cosine can be <= 0).
                    boolean fromVector = a.matchSources.contains("vector");
                    double displayScore = fromVector
                            ? Math.min(0.999, a.vectorScore + (a.matchSources.contains("keyword") ? 0.05 : 0.0))
                            : Math.min(0.85, 0.45 + a.lexicalScore * 0.35);
                    return new FusedHit(
                            a.item.getDocId(),
                            a.item.getKbId(),
                            a.item.getFilename(),
                            a.item.getChunkIndex(),
                            a.item.getContent(),
                            round4(displayScore),
                            round4(a.rrfScore),
                            String.join("+", a.matchSources)
                    );
                })
                .toList();
    }

    private double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }

    private static class Accumulator {
        final RankedItem item;
        double rrfScore = 0.0;
        double vectorScore = 0.0;
        double lexicalScore = 0.0;
        final Set<String> matchSources = new LinkedHashSet<>();

        Accumulator(RankedItem item) {
            this.item = item;
        }
    }

    @Data
    @AllArgsConstructor
    public static class RankedItem {
        private String key;
        private Long docId;
        private Long kbId;
        private String filename;
        private int chunkIndex;
        private String content;
        private double score;
    }

    @Data
    @AllArgsConstructor
    public static class FusedHit {
        private Long docId;
        private Long kbId;
        private String filename;
        private int chunkIndex;
        private String content;
        private double score;
        private double rrfScore;
        private String source;
    }
}
