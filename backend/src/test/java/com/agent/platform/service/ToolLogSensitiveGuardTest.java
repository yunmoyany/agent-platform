package com.agent.platform.service;

import com.agent.platform.entity.AiToolLog;
import com.agent.platform.mapper.MessageMapper;
import com.agent.platform.mapper.ToolLogMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.core.conditions.Wrapper;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Reproduction + regression coverage for the tool audit-log leak guard:
 * credential / internal-infra patterns must be masked before persistence, truncation must be
 * code-point safe (no split surrogate pair), and logging failures must never break the tool flow.
 */
class ToolLogSensitiveGuardTest {

    @BeforeAll
    static void initMybatisPlusLambdaCache() {
        TableInfoHelper.initTableInfo(new org.apache.ibatis.builder.MapperBuilderAssistant(
                new MybatisConfiguration(), ""), AiToolLog.class);
    }

    private record Fixture(ToolLogService service, ToolLogMapper mapper) {}

    private Fixture newFixture() {
        ToolLogMapper mapper = mock(ToolLogMapper.class);
        MessageMapper messageMapper = mock(MessageMapper.class);
        return new Fixture(new ToolLogService(mapper, messageMapper, new SimpleMeterRegistry()), mapper);
    }

    @Test
    void credentialPatternsInParamsAndResultAreMaskedBeforePersist() {
        Fixture fx = newFixture();

        String params = "{\"sql\":\"SELECT * FROM users WHERE password='P@ssw0rd!23' AND api_key: 'sk-abcdef123456'\"}";
        String result = "token=tok-secret-987654; Authorization: Bearer ghp_AbCdEf1234567890; ok";

        fx.service().record(7L, 100L, 5L, "trace-x", "executeReadOnlySql", "BUILTIN", params, result,
                "SUCCESS", null, 12L);

        ArgumentCaptor<AiToolLog> captor = ArgumentCaptor.forClass(AiToolLog.class);
        verify(fx.mapper()).insert(captor.capture());
        AiToolLog row = captor.getValue();

        assertNotEquals(params, row.getToolParams());
        assertFalse(row.getToolParams().contains("P@ssw0rd!23"), "plaintext password must be masked: " + row.getToolParams());
        assertFalse(row.getToolParams().contains("sk-abcdef123456"), "plaintext api key must be masked: " + row.getToolParams());
        assertTrue(row.getToolParams().contains("***"));

        assertNotEquals(result, row.getToolResult());
        assertFalse(row.getToolResult().contains("tok-secret-987654"), "plaintext token must be masked: " + row.getToolResult());
        assertFalse(row.getToolResult().contains("ghp_AbCdEf1234567890"), "Bearer token must be masked: " + row.getToolResult());
    }

    @Test
    void internalInfraDetailsInErrorMessageAreMasked() {
        Fixture fx = newFixture();

        String rawError = "连接失败: jdbc:mysql://10.20.30.40:3306/agent_platform 不可达";
        fx.service().record(7L, 100L, 5L, "trace-y", "getWeather", "BUILTIN", "{}", null,
                "ERROR", rawError, 30L);

        ArgumentCaptor<AiToolLog> captor = ArgumentCaptor.forClass(AiToolLog.class);
        verify(fx.mapper()).insert(captor.capture());
        String stored = captor.getValue().getErrorMessage();

        assertNotNull(stored);
        assertFalse(stored.contains("10.20.30.40"), "internal IP must be masked: " + stored);
        assertFalse(stored.contains("agent_platform"), "internal DB name must be masked: " + stored);
        assertFalse(stored.contains("3306"), "internal port must be masked: " + stored);
        assertFalse(stored.toLowerCase().contains("jdbc:mysql"), "JDBC URL must be masked: " + stored);
        assertTrue(stored.contains("已隐藏"), "infra detail must carry the shared sanitizer's hidden label: " + stored);
    }

    @Test
    void truncationIsCodePointSafeAndDoesNotSplitEmojiSurrogatePair() {
        Fixture fx = newFixture();

        // 4000 plain chars + one 2-codepoint emoji; params budget is 4000, so the emoji must be
        // dropped whole, not persisted as a half surrogate.
        String emoji = "😀";
        String longParams = "x".repeat(4000) + emoji;
        fx.service().record(7L, 100L, 5L, "trace-z", "calculate", "BUILTIN", longParams, null,
                "SUCCESS", null, 1L);

        ArgumentCaptor<AiToolLog> captor = ArgumentCaptor.forClass(AiToolLog.class);
        verify(fx.mapper()).insert(captor.capture());
        String stored = captor.getValue().getToolParams();
        assertNotNull(stored);
        assertTrue(stored.length() <= 4003, "stored params stay within budget: " + stored.length());
        // The emoji must not survive as a lone surrogate at the tail.
        assertTrue(stored.codePointCount(0, stored.length()) <= 4003, "code-point count bounded: " + stored.codePointCount(0, stored.length()));
        assertFalse(stored.endsWith("\uD83D") || stored.endsWith("\uDE00"), "no half surrogate at tail");
    }

    @Test
    void nullBlankAndMaskingFailureDoNotBreakRecord() {
        Fixture fx = newFixture();

        assertDoesNotThrow(() -> fx.service().record(7L, null, null, null, null, null, null, null, null, null, 0L));
        verify(fx.mapper()).insert(any(AiToolLog.class));
    }

    @Test
    void queryLogsIsScopedToCurrentUserId() {
        Fixture fx = newFixture();
        when(fx.mapper().selectPage(any(), any())).thenReturn(
                new com.baomidou.mybatisplus.extension.plugins.pagination.Page<>());

        fx.service().queryLogs(7L, "getWeather", "BUILTIN", "SUCCESS", 1, 20);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Wrapper<AiToolLog>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(fx.mapper()).selectPage(any(), captor.capture());
        String segment = captor.getValue().getSqlSegment();
        assertTrue(segment.contains("user_id"), "query must filter by tenant user_id: " + segment);
    }

    @Test
    void statsAggregationIsScopedToCurrentUserId() {
        Fixture fx = newFixture();
        when(fx.mapper().summarizeByUser(7L)).thenReturn(java.util.Map.of());
        when(fx.mapper().topToolsByUser(7L)).thenReturn(java.util.List.of());
        MessageMapper messageMapper = mock(MessageMapper.class);
        when(messageMapper.summarizeAssistantTokensByUser(7L)).thenReturn(java.util.Map.of());

        ToolLogService service = new ToolLogService(fx.mapper(), messageMapper, new SimpleMeterRegistry());
        service.stats(7L);

        verify(fx.mapper()).summarizeByUser(7L);
        verify(fx.mapper()).topToolsByUser(7L);
        verify(messageMapper).summarizeAssistantTokensByUser(7L);
    }
}
