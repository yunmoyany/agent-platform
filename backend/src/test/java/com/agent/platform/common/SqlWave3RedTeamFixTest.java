package com.agent.platform.common;

import com.agent.platform.config.SqlToolProperties;
import com.agent.platform.tool.AgentTools;
import com.agent.platform.tool.ToolContextHolder;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * Wave 3 red-team regression suite covering empirically reproduced vulnerabilities found on main:
 *  1. Forward-declared / non-recursive self-referencing CTE aliases shadowing physical tables and
 *     bypassing BOTH table allowlists (hard-deny sys_user / ai_model_provider) AND tenant user_id filters.
 *  2. Sensitive column masking bypass via `AS alias` or expressions like CONCAT(phone, '').
 *  3. Missing `password_hash` / `api_key_enc` / `tool_params` / `tool_result` in default masked columns.
 *  4. Raw JDBC/SQL exception messages (with internal IPs, JDBC URLs, credentials) leaking to LLM & SSE.
 */
class SqlWave3RedTeamFixTest {

    private static final Set<String> ALLOWED_NORM = Set.of(
            "aisession", "aimessage", "aitoollog", "democity",
            "aiagent", "aidocument", "aiknowledgebase", "aievalrun");

    @AfterEach
    void cleanup() {
        ToolContextHolder.clear();
    }

    @Test
    void forwardCteAliasOnTenantTableStillGetsTenantPredicateInjectedOnPhysicalInnerTable() {
        String sql = "WITH a AS (SELECT * FROM ai_message), ai_message AS (SELECT id FROM demo_city) SELECT * FROM a";
        String out = SafeSqlValidator.validateForTenant(sql, 42L);
        assertDoesNotThrow(() -> SqlToolTableGuard.checkAllowed(out, ALLOWED_NORM));

        // Inner physical ai_message inside CTE a (declared before CTE ai_message) is a real physical
        // table in MySQL, so it MUST carry the tenant predicate.
        assertTrue(out.contains("WITH a AS (SELECT * FROM ai_message WHERE ai_message.user_id = 42)"), out);
        // Outer reference to `a` is a CTE and must not get a bogus `a.user_id` filter
        assertFalse(out.contains("a.user_id"), out);
    }

    @Test
    void nonRecursiveSelfShadowedCteWithDecoyDoesNotEscapeTenantFilter() {
        String sql = "WITH ai_message AS (SELECT * FROM ai_message), d AS (SELECT * FROM demo_city) SELECT * FROM ai_message";
        String out = SafeSqlValidator.validateForTenant(sql, 99L);
        assertTrue(out.contains("user_id = 99"), "Self-referencing non-recursive CTE inner physical table must be tenant-filtered: " + out);
        // Outer reference to CTE `ai_message` in SELECT * FROM ai_message is a CTE reference (no `ai_message.user_id` outside CTE body)
        assertTrue(out.contains("FROM ai_message LIMIT 50") || out.contains("FROM ai_message WHERE"), out);
    }

    @Test
    void forwardCteAliasAndSelfShadowCannotReachHardDeniedSysUserOrModelProvider() {
        List<String> attacks = List.of(
                "WITH a AS (SELECT password_hash AS p FROM sys_user), sys_user AS (SELECT * FROM demo_city) SELECT * FROM a",
                "WITH a AS (SELECT * FROM ai_model_provider), ai_model_provider AS (SELECT * FROM demo_city) SELECT * FROM a",
                "WITH sys_user AS (SELECT * FROM sys_user), d AS (SELECT * FROM demo_city) SELECT * FROM sys_user",
                "WITH ai_model_provider AS (SELECT * FROM ai_model_provider), d AS (SELECT * FROM demo_city) SELECT * FROM ai_model_provider",
                "WITH a AS (SELECT password_hash AS x FROM `sys_user`), `sys_user` AS (SELECT * FROM demo_city) SELECT * FROM a"
        );
        for (String sql : attacks) {
            assertThrows(IllegalArgumentException.class, () -> SafeSqlValidator.validateForTenant(sql, 1L),
                    "SafeSqlValidator must reject: " + sql);
            assertThrows(IllegalArgumentException.class,
                    () -> SqlToolTableGuard.checkAllowed(sql, ALLOWED_NORM),
                    "SqlToolTableGuard must independently reject: " + sql);
        }
    }

    @Test
    void tableShorthandAndTempTableSelectIntoAreBlocked() {
        assertThrows(IllegalArgumentException.class, () -> SafeSqlValidator.validateForTenant("TABLE ai_message", 1L));
        assertThrows(IllegalArgumentException.class,
                () -> SafeSqlValidator.validateForTenant("SELECT * FROM demo_city INTO TEMPORARY TABLE tmp_x", 1L));
    }

    @Test
    void legitimateCtesAndRecursiveSelfReferenceStillWork() {
        String cte = SafeSqlValidator.validateForTenant(
                "WITH mine AS (SELECT id, title FROM ai_session) SELECT COUNT(*) AS cnt FROM mine", 7L);
        assertTrue(cte.contains("ai_session.user_id = 7"), cte);
        assertFalse(cte.contains("mine.user_id"), cte);
        assertDoesNotThrow(() -> SqlToolTableGuard.checkAllowed(cte, ALLOWED_NORM));

        String rec = SafeSqlValidator.validateForTenant(
                "WITH RECURSIVE nums AS (SELECT 1 AS n FROM demo_city WHERE id = 1 UNION ALL SELECT n + 1 FROM nums WHERE n < 5) SELECT SUM(n) FROM nums",
                7L);
        assertDoesNotThrow(() -> SqlToolTableGuard.checkAllowed(rec, ALLOWED_NORM));
    }

    @Test
    void sensitiveColumnAliasAndExpressionBypassAreRejectedWhileDirectAndCountWork() {
        SqlToolProperties props = new SqlToolProperties();
        Set<String> masked = props.normalizedMaskedColumns();

        assertThrows(IllegalArgumentException.class, () -> SqlToolTableGuard.checkAllowed(
                "SELECT phone AS p FROM ai_session", ALLOWED_NORM, masked));
        assertThrows(IllegalArgumentException.class, () -> SqlToolTableGuard.checkAllowed(
                "SELECT CONCAT(phone, '') AS x FROM ai_session", ALLOWED_NORM, masked));
        assertThrows(IllegalArgumentException.class, () -> SqlToolTableGuard.checkAllowed(
                "SELECT (SELECT phone FROM ai_session LIMIT 1) AS x FROM demo_city", ALLOWED_NORM, masked));
        assertThrows(IllegalArgumentException.class, () -> SqlToolTableGuard.checkAllowed(
                "SELECT api_key_enc AS safe_name FROM ai_model_provider", ALLOWED_NORM, masked));

        // Allowed: direct column name (masked by label) and COUNT(phone)
        assertDoesNotThrow(() -> SqlToolTableGuard.checkAllowed(
                "SELECT phone FROM ai_session", ALLOWED_NORM, masked));
        assertDoesNotThrow(() -> SqlToolTableGuard.checkAllowed(
                "SELECT COUNT(phone) AS cnt FROM ai_session", ALLOWED_NORM, masked));
    }

    @Test
    void defaultMaskedColumnsIncludeRealPasswordHashApiKeyEncAndToolPayloadColumns() {
        SqlToolProperties props = new SqlToolProperties();
        Set<String> m = props.normalizedMaskedColumns();
        assertTrue(m.contains("passwordhash"));
        assertTrue(m.contains("apikeyenc"));
        assertTrue(m.contains("toolparams"));
        assertTrue(m.contains("toolresult"));
        assertTrue(m.contains("password"));
        assertTrue(m.contains("apikey"));
    }

    private AgentTools buildAgentToolsWithMockJdbc(JdbcTemplate jdbc) {
        TransactionTemplate tx = mock(TransactionTemplate.class);
        when(tx.execute(any())).thenAnswer(inv -> {
            TransactionCallback<?> cb = inv.getArgument(0);
            return cb.doInTransaction(mock(TransactionStatus.class));
        });
        return new AgentTools(null, jdbc, tx, new ObjectMapper(), new SqlToolProperties(), new SimpleMeterRegistry());
    }

    @Test
    void executeReadOnlySqlNeverLeaksJdbcUrlsIpsOrCredentialsOnDatabaseFailure() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.query(anyString(), any(ResultSetExtractor.class))).thenThrow(new RuntimeException(
                "BadSqlGrammarException: Table 'secret_db.x' doesn't exist at jdbc:mysql://10.9.8.7:3306/secret_db?password=topSecretPwd"));
        AgentTools tools = buildAgentToolsWithMockJdbc(jdbc);
        ToolContextHolder.bind(42L);

        String out = tools.executeReadOnlySql("SELECT id FROM demo_city");
        assertTrue(out.contains("失败"), out);
        assertFalse(out.contains("10.9.8.7"));
        assertFalse(out.contains("jdbc:mysql"));
        assertFalse(out.contains("topSecretPwd"));
        assertFalse(out.contains("secret_db"));
    }

    @Test
    void executeReadOnlySqlEndToEndMasksSensitiveColumnsAndBlocksAliasBypass() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.query(anyString(), any(ResultSetExtractor.class))).thenReturn(List.of(Map.of(
                "phone", "13800001234", "tool_params", "{\"apiKey\":\"sk-live-123\"}", "city", "北京")));
        AgentTools tools = buildAgentToolsWithMockJdbc(jdbc);
        ToolContextHolder.bind(42L);

        String safeOut = tools.executeReadOnlySql("SELECT phone, tool_params, name AS city FROM ai_session");
        assertTrue(safeOut.contains("***MASKED***"), safeOut);
        assertFalse(safeOut.contains("13800001234"), safeOut);
        assertFalse(safeOut.contains("sk-live-123"), safeOut);

        // Alias bypass rejected before JDBC is called
        clearInvocations(jdbc);
        String aliasOut = tools.executeReadOnlySql("SELECT phone AS p FROM ai_session");
        assertTrue(aliasOut.contains("失败"), aliasOut);
        verify(jdbc, never()).query(anyString(), any(ResultSetExtractor.class));
    }
}

