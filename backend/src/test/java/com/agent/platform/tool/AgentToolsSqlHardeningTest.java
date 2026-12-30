package com.agent.platform.tool;

import com.agent.platform.config.SqlToolProperties;
import com.agent.platform.mapper.CityMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.*;

/**
 * Contract and observability tests for the hardened read-only SQL tool execution path:
 * validator + second-layer guard, result masking, success/error timer tags, slow-query counter,
 * and zero DB interaction on any rejection. Mock JDBC/transaction only; no Spring context,
 * no real MySQL/Redis/Qdrant.
 */
class AgentToolsSqlHardeningTest {

    private CityMapper cityMapper;
    private JdbcTemplate sqlJdbc;
    private TransactionTemplate tx;
    private MeterRegistry registry;

    @AfterEach
    void clearContext() {
        ToolContextHolder.clear();
    }

    private AgentTools buildTools(SqlToolProperties props, MeterRegistry meterRegistry) {
        cityMapper = mock(CityMapper.class);
        sqlJdbc = mock(JdbcTemplate.class);
        tx = mock(TransactionTemplate.class);
        when(tx.execute(any())).thenAnswer(invocation -> {
            TransactionCallback<?> callback = invocation.getArgument(0);
            return callback.doInTransaction(mock(TransactionStatus.class));
        });
        return new AgentTools(cityMapper, sqlJdbc, tx, new ObjectMapper(), props, meterRegistry);
    }

    @Test
    void successQueryRecordsSuccessTimerAndMasksSensitiveColumn() {
        SqlToolProperties props = new SqlToolProperties();
        registry = new SimpleMeterRegistry();
        AgentTools tools = buildTools(props, registry);

        when(sqlJdbc.query(anyString(), any(ResultSetExtractor.class))).thenReturn(List.of(
                Map.of("tool_name", "web_search", "password", "p@ssw0rd", "cnt", 5L)));
        ToolContextHolder.bind(7L);

        String result = tools.executeReadOnlySql(
                "SELECT tool_name, COUNT(*) AS cnt FROM ai_tool_log GROUP BY tool_name");

        assertTrue(result.contains("web_search"), "结果应包含工具名: " + result);
        assertTrue(result.contains("***MASKED***"), "敏感列必须被掩码: " + result);
        assertFalse(result.contains("p@ssw0rd"), "明文密码不得出现在结果中: " + result);

        Timer success = registry.find("sql.tool.query").tag("outcome", "success").timer();
        assertNotNull(success, "成功查询必须记录 sql.tool.query 成功计时器");
        assertEquals(1, success.count());
        assertNull(registry.find("sql.tool.slow").counter(), "未超阈值不应计慢查询");

        verify(sqlJdbc).query(argThat((String sql) -> sql.contains("ai_tool_log.user_id = 7")),
                any(ResultSetExtractor.class));
        verify(tx).execute(any());
        verifyNoInteractions(cityMapper);
    }

    @Test
    void validatorFailureRecordsErrorTimerAndZeroDbInteractions() {
        SqlToolProperties props = new SqlToolProperties();
        registry = new SimpleMeterRegistry();
        AgentTools tools = buildTools(props, registry);
        ToolContextHolder.bind(7L);

        String result = tools.executeReadOnlySql("SELECT * FROM sys_user");

        assertTrue(result.contains("失败"), "校验失败应返回错误提示: " + result);
        Timer error = registry.find("sql.tool.query").tag("outcome", "error").timer();
        assertNotNull(error, "失败查询必须记录 sql.tool.query 错误计时器");
        assertEquals(1, error.count());

        verifyNoInteractions(sqlJdbc, tx);
    }

    @Test
    void guardDeniesNarrowAllowlistWithoutTouchingDatabase() {
        SqlToolProperties props = new SqlToolProperties();
        // Operator narrows the dynamic allowlist to demo_city only.
        props.setAllowedTables(List.of("demo_city"));
        registry = new SimpleMeterRegistry();
        AgentTools tools = buildTools(props, registry);
        ToolContextHolder.bind(7L);

        String result = tools.executeReadOnlySql("SELECT tool_name FROM ai_tool_log");

        assertTrue(result.contains("失败"), "第二道白名单应拒绝非允许表: " + result);
        Timer error = registry.find("sql.tool.query").tag("outcome", "error").timer();
        assertNotNull(error);
        assertEquals(1, error.count());

        verifyNoInteractions(sqlJdbc, tx);
    }

    @Test
    void slowQueryCounterRecordsWhenThresholdIsReached() {
        SqlToolProperties props = new SqlToolProperties();
        props.setSlowQueryMs(0L); // every query counts as slow for the test
        registry = new SimpleMeterRegistry();
        AgentTools tools = buildTools(props, registry);

        when(sqlJdbc.query(anyString(), any(ResultSetExtractor.class))).thenReturn(List.of(
                Map.of("name", "武汉", "population", 1200L)));
        ToolContextHolder.bind(1L);

        String result = tools.executeReadOnlySql("SELECT name, population FROM demo_city");

        assertTrue(result.contains("武汉"));
        assertNotNull(registry.find("sql.tool.slow").counter(), "超阈值必须记录慢查询计数");
        assertEquals(1, registry.find("sql.tool.slow").counter().count());
        Timer success = registry.find("sql.tool.query").tag("outcome", "success").timer();
        assertNotNull(success);
        assertEquals(1, success.count());
    }

    @Test
    void legacyConstructorWithNullDependenciesStillWorks() {
        // Backward-compatible 4-arg constructor: null props/registry fall back to safe defaults.
        cityMapper = mock(CityMapper.class);
        sqlJdbc = mock(JdbcTemplate.class);
        tx = mock(TransactionTemplate.class);
        when(tx.execute(any())).thenAnswer(invocation -> {
            TransactionCallback<?> callback = invocation.getArgument(0);
            return callback.doInTransaction(mock(TransactionStatus.class));
        });
        AgentTools tools = new AgentTools(cityMapper, sqlJdbc, tx, new ObjectMapper());

        when(sqlJdbc.query(anyString(), any(ResultSetExtractor.class))).thenReturn(List.of(
                Map.of("name", "成都", "population", 2100L)));
        ToolContextHolder.bind(1L);

        String result = tools.executeReadOnlySql("SELECT name, population FROM demo_city");
        assertTrue(result.contains("成都"), "旧构造器路径应正常执行: " + result);
        verify(sqlJdbc).query(anyString(), any(ResultSetExtractor.class));
    }

    @Test
    void errorOnServiceExceptionIsTaggedAndResultsAreNotRendered() {
        SqlToolProperties props = new SqlToolProperties();
        registry = new SimpleMeterRegistry();
        AgentTools tools = buildTools(props, registry);
        when(sqlJdbc.query(anyString(), any(ResultSetExtractor.class))).thenThrow(new RuntimeException("db down"));
        ToolContextHolder.bind(7L);

        String result = tools.executeReadOnlySql("SELECT tool_name FROM ai_tool_log");

        assertTrue(result.contains("失败"));
        Timer error = registry.find("sql.tool.query").tag("outcome", "error").timer();
        assertNotNull(error);
        assertEquals(1, error.count());
        // Success timer must not be recorded for the failed execution.
        assertNull(registry.find("sql.tool.query").tag("outcome", "success").timer());
    }
}
