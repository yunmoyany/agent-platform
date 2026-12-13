package com.agent.platform.service;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class RagEvalMetricsTest {

    @Test
    void shouldComputeFirstMatchRankAccurately() {
        var hits = List.of(
                new HybridSearchFusion.FusedHit(1L, 1L, "docA.md", 0, "ArrayList 默认容量 10", 0.88, 0.02, "vector"),
                new HybridSearchFusion.FusedHit(1L, 1L, "docA.md", 1, "ConcurrentHashMap 使用 CAS 加 synchronized", 0.81, 0.018, "vector+keyword")
        );
        assertEquals(1, RagEvalService.findFirstMatchRank(hits, "默认容量", null));
        assertEquals(2, RagEvalService.findFirstMatchRank(hits, "CAS", "docA"));
        assertEquals(0, RagEvalService.findFirstMatchRank(hits, "不存在的关键词", null));
    }
}
