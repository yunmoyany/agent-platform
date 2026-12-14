package com.agent.platform.service;

import com.agent.platform.mapper.MessageMapper;
import com.agent.platform.mapper.ToolLogMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class ToolLogServiceStatsTest {

    @Test
    void statsUsesSqlPushDownAggregationWithoutLoadingLongtextRows() {
        ToolLogMapper toolLogMapper = mock(ToolLogMapper.class);
        MessageMapper messageMapper = mock(MessageMapper.class);

        when(toolLogMapper.summarizeByUser(7L)).thenReturn(Map.of(
                "totalCalls", 150L,
                "successCalls", 147L,
                "avgLatencyMs", 95L
        ));
        when(toolLogMapper.topToolsByUser(7L)).thenReturn(List.of(
                Map.of("toolName", "searchKnowledgeBase", "cnt", 72L),
                Map.of("toolName", "executeReadOnlySql", "cnt", 25L)
        ));
        when(messageMapper.summarizeAssistantTokensByUser(7L)).thenReturn(Map.of(
                "totalMessages", 88L,
                "promptTokens", 42000L,
                "completionTokens", 18500L
        ));

        ToolLogService service = new ToolLogService(toolLogMapper, messageMapper, new SimpleMeterRegistry());
        Map<String, Object> stats = service.stats(7L);

        assertEquals(150L, stats.get("totalCalls"));
        assertEquals(147L, stats.get("successCalls"));
        assertEquals(98.0, stats.get("successRate"));
        assertEquals(95L, stats.get("avgLatencyMs"));
        assertEquals(60500L, stats.get("totalTokens"));

        // Verify zero full-row selectList queries (avoids pulling LONGTEXT columns into JVM heap)
        verify(toolLogMapper, never()).selectList(any());
        verify(messageMapper, never()).selectList(any());
    }

    @Test
    void statsHandlesNewUserWithZeroRecordsCleanly() {
        ToolLogMapper toolLogMapper = mock(ToolLogMapper.class);
        MessageMapper messageMapper = mock(MessageMapper.class);
        when(toolLogMapper.summarizeByUser(99L)).thenReturn(Map.of());
        when(toolLogMapper.topToolsByUser(99L)).thenReturn(List.of());
        when(messageMapper.summarizeAssistantTokensByUser(99L)).thenReturn(Map.of());

        ToolLogService service = new ToolLogService(toolLogMapper, messageMapper, new SimpleMeterRegistry());
        Map<String, Object> stats = service.stats(99L);

        assertEquals(0L, stats.get("totalCalls"));
        assertEquals(100.0, stats.get("successRate"));
        assertEquals(0L, stats.get("totalTokens"));
    }
}
