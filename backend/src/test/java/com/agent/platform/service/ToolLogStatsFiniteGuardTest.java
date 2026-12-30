package com.agent.platform.service;

import com.agent.platform.mapper.MessageMapper;
import com.agent.platform.mapper.ToolLogMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * stats 聚合除零与有限性守卫：零调用 / 成功率越界 / 异常类型下，successRate 必须是
 * [0,100] 内的有限 double，序列化后的 JSON 不得出现 NaN / Infinity 非标准 token。
 */
class ToolLogStatsFiniteGuardTest {

    private ToolLogService serviceFor(Map<String, Object> summary, Map<String, Object> msgSummary) {
        ToolLogMapper toolLogMapper = mock(ToolLogMapper.class);
        MessageMapper messageMapper = mock(MessageMapper.class);
        when(toolLogMapper.summarizeByUser(7L)).thenReturn(summary);
        when(toolLogMapper.topToolsByUser(7L)).thenReturn(List.of());
        when(messageMapper.summarizeAssistantTokensByUser(7L)).thenReturn(msgSummary);
        return new ToolLogService(toolLogMapper, messageMapper, new SimpleMeterRegistry());
    }

    private static Map<String, Object> empty() {
        return Map.of();
    }

    @Test
    void zeroCallsYieldFiniteHundredPercentSuccessRate() {
        ToolLogService service = serviceFor(empty(), empty());
        Map<String, Object> stats = service.stats(7L);

        assertEquals(0L, stats.get("totalCalls"));
        assertEquals(100.0, stats.get("successRate"));
        assertEquals(0L, stats.get("avgLatencyMs"));
        double rate = (double) stats.get("successRate");
        assertTrue(Double.isFinite(rate), "successRate 必须为有限值");
        assertTrue(rate >= 0 && rate <= 100, "successRate 落在 [0,100]");
    }

    @Test
    void successCallsExceedingTotalAreClampedToHundredPercent() {
        // 防御性输入：成功数 > 总数（正常 SQL 不会出现，这里验证钳制不产生越界比例）
        ToolLogService service = serviceFor(
                Map.of("totalCalls", 10L, "successCalls", 20L, "avgLatencyMs", 80L), empty());
        Map<String, Object> stats = service.stats(7L);

        double rate = (double) stats.get("successRate");
        assertEquals(100.0, rate);
        assertTrue(Double.isFinite(rate));
    }

    @Test
    void zeroSuccessWithCallsReturnsZeroRate() {
        ToolLogService service = serviceFor(
                Map.of("totalCalls", 5L, "successCalls", 0L, "avgLatencyMs", 42L), empty());
        Map<String, Object> stats = service.stats(7L);

        assertEquals(0.0, (double) stats.get("successRate"));
        assertEquals(42L, stats.get("avgLatencyMs"));
    }

    @Test
    void serializedStatsContainNoNanOrInfinityToken() throws Exception {
        ToolLogService service = serviceFor(empty(), empty());
        Map<String, Object> stats = service.stats(7L);

        String json = new ObjectMapper().writeValueAsString(stats);
        assertFalse(json.contains("NaN"), "JSON 不得序列化出 NaN: " + json);
        assertFalse(json.contains("Infinity"), "JSON 不得序列化出 Infinity: " + json);
    }
}
