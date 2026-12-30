package com.agent.platform.ragfusion;

import com.agent.platform.service.HybridSearchFusion;
import com.agent.platform.service.HybridSearchFusion.FusedHit;
import com.agent.platform.service.HybridSearchFusion.RankedItem;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 融合 / 排序链路的数值边界安全测试：NaN、正负无穷、越界分数（&gt;1、负值）输入下不抛异常、
 * 排序结果确定且稳定，NaN 不得凭原始分排到合法高分结果之前。
 *
 * <p>融合排序键是 RRF 分（按排名累加，恒为有限正数），原始余弦/词法分只用于展示分推导，
 * 不参与排序；本测试固定这一契约，防止后续重构把原始分误接入比较器。</p>
 */
class FusionNumericEdgeTest {

    private final HybridSearchFusion fusion = new HybridSearchFusion();

    private static RankedItem vector(String key, int chunkIndex, double score) {
        return new RankedItem(key, 10L, 9L, "doc.md", chunkIndex, "content-" + chunkIndex, score);
    }

    @Test
    @DisplayName("向量路含 NaN / 正负无穷 / >1 / 负分：不抛异常，合法高分结果不被挤出前列")
    void poisonedVectorScoresDoNotThrowAndDoNotDisplaceLegitHit() {
        List<RankedItem> vector = List.of(
                vector("1:0", 0, 0.90),            // 合法高分，向量路排名第 1
                vector("2:0", 1, Double.NaN),      // NaN 余弦
                vector("3:0", 2, Double.POSITIVE_INFINITY),
                vector("4:0", 3, Double.NEGATIVE_INFINITY),
                vector("5:0", 4, 1.5),             // 越界 >1
                vector("6:0", 5, -0.30));          // 负余弦
        List<RankedItem> lexical = List.of();

        List<FusedHit> fused = assertDoesNotThrow(() -> fusion.fuse(vector, lexical, 10));

        assertEquals(6, fused.size());
        // 排序键为 RRF 分：向量路排名第 1 的合法条目必须排在所有被污染条目之前
        assertEquals(0, fused.get(0).getChunkIndex(), "RRF 排名第 1 的合法结果应排在首位");
        assertEquals(10L, fused.get(0).getDocId());
    }

    @Test
    @DisplayName("词法路含 NaN / 越界分：融合不抛异常，条目数量与 key 集合稳定")
    void poisonedLexicalScoresAreTolerated() {
        List<RankedItem> vector = List.of(vector("1:0", 0, 0.9));
        List<RankedItem> lexical = List.of(
                new RankedItem("2:0", 11L, 9L, "lex.md", 0, "lex-nan", Double.NaN),
                new RankedItem("3:0", 12L, 9L, "lex.md", 1, "lex-inf", Double.POSITIVE_INFINITY),
                new RankedItem("4:0", 13L, 9L, "lex.md", 2, "lex-over", 1.5),
                new RankedItem("5:0", 14L, 9L, "lex.md", 3, "lex-neg", -0.2));

        List<FusedHit> fused = assertDoesNotThrow(() -> fusion.fuse(vector, lexical, 10));

        assertEquals(5, fused.size());
    }

    @Test
    @DisplayName("相同输入两次融合结果顺序完全一致（排序确定性，无 NaN 抖动）")
    void fusionIsDeterministicUnderRepeatedRuns() {
        List<RankedItem> vector = List.of(
                vector("1:0", 0, 0.88),
                vector("2:0", 1, Double.NaN),
                vector("3:0", 2, 0.77),
                vector("4:0", 3, -0.1));
        List<RankedItem> lexical = List.of(
                new RankedItem("3:0", 12L, 9L, "lex.md", 2, "lex", 0.66),
                new RankedItem("5:0", 14L, 9L, "lex.md", 4, "lex2", Double.POSITIVE_INFINITY));

        List<FusedHit> first = fusion.fuse(vector, lexical, 10);
        List<FusedHit> second = fusion.fuse(vector, lexical, 10);

        assertEquals(first.size(), second.size());
        for (int i = 0; i < first.size(); i++) {
            assertEquals(first.get(i).getDocId(), second.get(i).getDocId());
            assertEquals(first.get(i).getChunkIndex(), second.get(i).getChunkIndex());
        }
    }

    @Test
    @DisplayName("NaN 原始分不会被当作合法高分：展示分可为 NaN，但不得改变 RRF 排名")
    void nanRawScoreDoesNotPromoteLegitOrder() {
        // 被 NaN 污染的条目在向量路排名靠后，合法条目排名靠前；
        // 即便 NaN 展示分不可比较，RRF 排序仍应让靠前排名的合法条目居前。
        List<RankedItem> vector = List.of(
                vector("1:0", 0, 0.95),
                vector("2:0", 1, Double.NaN));

        List<FusedHit> fused = fusion.fuse(vector, List.of(), 10);

        assertEquals(0, fused.get(0).getChunkIndex());
        assertEquals(1, fused.get(1).getChunkIndex());
    }

    @Test
    @DisplayName("空双路输入返回空列表，不抛异常")
    void emptyBothRoutesReturnEmpty() {
        assertTrue(fusion.fuse(List.of(), List.of(), 10).isEmpty());
        assertTrue(fusion.fuse(List.of(), List.of(), 0).isEmpty());
        assertTrue(fusion.fuse(List.of(), List.of(), Integer.MAX_VALUE).isEmpty());
    }
}
