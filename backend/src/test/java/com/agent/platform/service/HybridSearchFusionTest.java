package com.agent.platform.service;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class HybridSearchFusionTest {

    private final HybridSearchFusion fusion = new HybridSearchFusion();

    @Test
    void shouldBoostItemsMatchedByBothVectorAndKeyword() {
        var vectorHits = List.of(
                new HybridSearchFusion.RankedItem("1:0", 1L, 1L, "a.md", 0, "vector top", 0.85),
                new HybridSearchFusion.RankedItem("1:1", 1L, 1L, "a.md", 1, "both match", 0.80)
        );
        var lexicalHits = List.of(
                new HybridSearchFusion.RankedItem("1:1", 1L, 1L, "a.md", 1, "both match", 1.0),
                new HybridSearchFusion.RankedItem("2:0", 2L, 1L, "b.md", 0, "keyword only", 0.6)
        );

        List<HybridSearchFusion.FusedHit> fused = fusion.fuse(vectorHits, lexicalHits, 3);
        assertEquals(3, fused.size());
        // Item "1:1" appears in both vector (#2) and keyword (#1), so RRF ranks it first
        assertEquals(1, fused.get(0).getChunkIndex());
        assertEquals("vector+keyword", fused.get(0).getSource());
        assertTrue(fused.get(0).getScore() > 0.80);
    }
}
