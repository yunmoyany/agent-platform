package com.agent.platform.ragfusion;

import com.agent.platform.service.HybridSearchFusion;
import com.agent.platform.service.HybridSearchFusion.FusedHit;
import com.agent.platform.service.HybridSearchFusion.RankedItem;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 向量 / 词法双路召回融合的去重稳定性测试。
 *
 * <p>融合去重 key 为复合串 {@code docId:chunkIndex}（两路在
 * {@code KnowledgeBaseService.searchVector / searchLexical} 中按同一格式拼装）：
 * 同一分块同时命中两路时合并为单条并累加 RRF 分，不同分块不得合并，重复出现同一 key 也不得输出两条。</p>
 */
class HybridFusionDedupTest {

    private final HybridSearchFusion fusion = new HybridSearchFusion();

    private static RankedItem item(String key, Long docId, int chunkIndex, String content, double score) {
        return new RankedItem(key, docId, 9L, "doc.md", chunkIndex, content, score);
    }

    @Test
    @DisplayName("同一分块同时命中向量与词法时合并为单条，来源标记 vector+keyword 且 RRF 分累加")
    void sameChunkInBothRoutesMergesIntoSingleAccumulator() {
        List<RankedItem> vector = List.of(
                item("7:3", 7L, 3, "vector top", 0.85),
                item("7:4", 7L, 4, "vector second", 0.70));
        List<RankedItem> lexical = List.of(
                item("7:3", 7L, 3, "vector top", 0.60),
                item("8:0", 8L, 0, "keyword only", 0.55));

        List<FusedHit> fused = fusion.fuse(vector, lexical, 10);

        assertEquals(3, fused.size(), "去重后应为 3 条（7:3 双路合并 + 7:4 + 8:0）");

        FusedHit dual = fused.stream().filter(h -> h.getChunkIndex() == 3 && h.getDocId() == 7L).findFirst().orElseThrow();
        assertEquals("vector+keyword", dual.getSource());
        // 双路命中的 RRF 分 = 向量路贡献 + 词法路贡献，必须严格大于单路向量贡献
        assertTrue(dual.getRrfScore() > 0.7 / (60 + 1), "双路 RRF 分应包含词法路累加值");
    }

    @Test
    @DisplayName("不同分块（同 docId 不同 chunkIndex / 同 chunkIndex 不同 docId）保持独立")
    void distinctChunksAreNotMerged() {
        List<RankedItem> vector = List.of(
                item("7:0", 7L, 0, "chunk A", 0.8),
                item("7:1", 7L, 1, "chunk B", 0.7));
        List<RankedItem> lexical = List.of(
                item("8:0", 8L, 0, "chunk C", 0.6));

        List<FusedHit> fused = fusion.fuse(vector, lexical, 10);

        assertEquals(3, fused.size());
        Set<String> keys = new HashSet<>();
        for (FusedHit h : fused) {
            assertTrue(keys.add(h.getDocId() + ":" + h.getChunkIndex()),
                    "输出中不得出现重复的 docId:chunkIndex：" + h.getDocId() + ":" + h.getChunkIndex());
        }
    }

    @Test
    @DisplayName("同一路由内重复 key 只输出一条（computeIfAbsent 合并）")
    void duplicateKeyWithinOneRouteDoesNotDuplicateOutput() {
        List<RankedItem> vector = List.of(
                item("5:2", 5L, 2, "first occurrence", 0.9),
                item("5:2", 5L, 2, "second occurrence", 0.8));
        List<RankedItem> lexical = List.of();

        List<FusedHit> fused = fusion.fuse(vector, lexical, 10);

        assertEquals(1, fused.size());
        assertEquals(5L, fused.get(0).getDocId());
        assertEquals(2, fused.get(0).getChunkIndex());
    }

    @Test
    @DisplayName("去重按复合 key 而非正文内容：正文相同但 key 不同不会合并")
    void dedupIsByKeyNotByContent() {
        String sharedContent = "identical text body";
        List<RankedItem> vector = List.of(item("1:0", 1L, 0, sharedContent, 0.9));
        List<RankedItem> lexical = List.of(item("2:0", 2L, 0, sharedContent, 0.9));

        List<FusedHit> fused = fusion.fuse(vector, lexical, 10);

        assertEquals(2, fused.size(), "key 不同（1:0 vs 2:0）即使正文相同也不得合并");
    }

    @Test
    @DisplayName("融合输出不含重复的 docId:chunkIndex 复合键（跨两路合计）")
    void outputHasNoDuplicateCompositeKeys() {
        List<RankedItem> vector = new ArrayList<>(List.of(
                item("1:0", 1L, 0, "a", 0.9),
                item("1:1", 1L, 1, "b", 0.8),
                item("2:0", 2L, 0, "c", 0.7)));
        List<RankedItem> lexical = new ArrayList<>(List.of(
                item("1:1", 1L, 1, "b", 0.6),
                item("3:0", 3L, 0, "d", 0.5)));

        List<FusedHit> fused = fusion.fuse(vector, lexical, 10);

        Set<String> seen = new HashSet<>();
        for (FusedHit h : fused) {
            String key = h.getDocId() + ":" + h.getChunkIndex();
            assertTrue(seen.add(key), "重复复合键 " + key);
        }
        assertEquals(4, fused.size());
    }
}
