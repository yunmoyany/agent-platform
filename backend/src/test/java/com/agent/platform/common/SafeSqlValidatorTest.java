package com.agent.platform.common;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SafeSqlValidatorTest {

    @Test
    void shouldAllowWhitelistedSelectCteAndEnforceAstLimit() {
        String s1 = SafeSqlValidator.validateAndNormalize("SELECT name, population FROM demo_city ORDER BY population DESC");
        assertTrue(s1.endsWith("LIMIT 50"), "Expected LIMIT 50 appended, got: " + s1);

        String s2 = SafeSqlValidator.validateAndNormalize("SELECT tool_name, COUNT(*) FROM ai_tool_log GROUP BY tool_name LIMIT 1000;");
        assertTrue(s2.contains("LIMIT 50"), "Expected LIMIT clamped to 50, got: " + s2);
        assertFalse(s2.contains(";"));

        String s3 = SafeSqlValidator.validateAndNormalize("SELECT name FROM demo_city LIMIT 10");
        assertTrue(s3.contains("LIMIT 10"), "Expected safe LIMIT <= 50 preserved, got: " + s3);

        // Legitimate CTE referencing allowlisted table
        String cte = SafeSqlValidator.validateAndNormalize(
                "WITH top_tools AS (SELECT tool_name, COUNT(*) AS cnt FROM ai_tool_log GROUP BY tool_name) " +
                        "SELECT tool_name, cnt FROM top_tools ORDER BY cnt DESC");
        assertTrue(cte.contains("LIMIT 50"), "Expected CTE query allowed with LIMIT 50, got: " + cte);
    }

    @Test
    void shouldBlockMutationsSensitiveTablesAndInjections() {
        assertThrows(IllegalArgumentException.class,
                () -> SafeSqlValidator.validateAndNormalize("DELETE FROM ai_session WHERE id = 1"));
        assertThrows(IllegalArgumentException.class,
                () -> SafeSqlValidator.validateAndNormalize("UPDATE demo_city SET population = 0"));
        assertThrows(IllegalArgumentException.class,
                () -> SafeSqlValidator.validateAndNormalize("SELECT * FROM sys_user"));
        assertThrows(IllegalArgumentException.class,
                () -> SafeSqlValidator.validateAndNormalize("SELECT api_key_enc FROM ai_model_provider"));
        assertThrows(IllegalArgumentException.class,
                () -> SafeSqlValidator.validateAndNormalize("SELECT * FROM demo_city; DROP TABLE demo_city"));
        assertThrows(IllegalArgumentException.class,
                () -> SafeSqlValidator.validateAndNormalize("SELECT SLEEP(10) FROM demo_city"));
        assertThrows(IllegalArgumentException.class,
                () -> SafeSqlValidator.validateAndNormalize("SELECT * FROM demo_city -- bypass"));
    }

    @Test
    void shouldBlockAdvancedAstBypassesSubqueryUnionCrossSchemaAndLocking() {
        // Subquery hiding sensitive table
        assertThrows(IllegalArgumentException.class,
                () -> SafeSqlValidator.validateAndNormalize(
                        "SELECT name FROM demo_city WHERE id IN (SELECT id FROM sys_user)"));
        // UNION exfiltration
        assertThrows(IllegalArgumentException.class,
                () -> SafeSqlValidator.validateAndNormalize(
                        "SELECT name FROM demo_city UNION SELECT username FROM sys_user"));
        // CTE hiding sensitive table
        assertThrows(IllegalArgumentException.class,
                () -> SafeSqlValidator.validateAndNormalize(
                        "WITH leaked AS (SELECT api_key_enc FROM ai_model_provider) SELECT * FROM leaked"));
        // Cross-schema / system schema access
        assertThrows(IllegalArgumentException.class,
                () -> SafeSqlValidator.validateAndNormalize("SELECT * FROM mysql.user"));
        assertThrows(IllegalArgumentException.class,
                () -> SafeSqlValidator.validateAndNormalize("SELECT * FROM agent_platform.demo_city"));
        assertThrows(IllegalArgumentException.class,
                () -> SafeSqlValidator.validateAndNormalize("SELECT table_name FROM information_schema.tables"));
        // Locking read & file write
        assertThrows(IllegalArgumentException.class,
                () -> SafeSqlValidator.validateAndNormalize("SELECT * FROM demo_city FOR UPDATE"));
        assertThrows(IllegalArgumentException.class,
                () -> SafeSqlValidator.validateAndNormalize("SELECT * FROM demo_city INTO OUTFILE '/tmp/x'"));
        // Side-effect function nested inside expression
        assertThrows(IllegalArgumentException.class,
                () -> SafeSqlValidator.validateAndNormalize("SELECT BENCHMARK(1000000, MD5('a')) FROM demo_city"));
        // Table-less SELECT & deep offset DoS
        assertThrows(IllegalArgumentException.class,
                () -> SafeSqlValidator.validateAndNormalize("SELECT 1"));
        assertThrows(IllegalArgumentException.class,
                () -> SafeSqlValidator.validateAndNormalize("SELECT name FROM demo_city LIMIT 50 OFFSET 5000"));
        assertThrows(IllegalArgumentException.class,
                () -> SafeSqlValidator.validateAndNormalize("SELECT name FROM demo_city LIMIT 5000, 50"));
    }

    @Test
    void shouldInjectTenantRowLevelIsolationAndDefeatOrPrecedenceEscape() {
        // Basic tenant table without WHERE
        String basic = SafeSqlValidator.validateForTenant("SELECT tool_name, COUNT(*) FROM ai_tool_log GROUP BY tool_name", 7L);
        assertTrue(basic.contains("ai_tool_log.user_id = 7"), "Expected tenant predicate, got: " + basic);

        // OR 1=1 escape attempt must be wrapped in parentheses before AND s.user_id = 7
        String orEscape = SafeSqlValidator.validateForTenant(
                "SELECT s.title FROM ai_session s WHERE s.id = 1 OR 1 = 1", 7L);
        assertTrue(orEscape.contains("(s.id = 1 OR 1 = 1) AND s.user_id = 7"),
                "Expected parenthesized WHERE preventing OR bypass, got: " + orEscape);

        // Multi-table JOIN must isolate BOTH tenant tables using their aliases
        String joined = SafeSqlValidator.validateForTenant(
                "SELECT s.title, m.role FROM ai_session s JOIN ai_message m ON s.id = m.session_id", 9L);
        assertTrue(joined.contains("s.user_id = 9") && joined.contains("m.user_id = 9"),
                "Expected both joined tables isolated, got: " + joined);

        // CTE & subquery touching tenant-scoped tables must also be rewritten
        String cte = SafeSqlValidator.validateForTenant(
                "WITH docs AS (SELECT filename, chunk_count FROM ai_document) SELECT * FROM docs", 11L);
        assertTrue(cte.contains("ai_document.user_id = 11"), "Expected CTE inner table isolated, got: " + cte);

        // Shared demo_city table must NOT receive user_id predicate even with tenantId
        String shared = SafeSqlValidator.validateForTenant("SELECT name FROM demo_city", 7L);
        assertFalse(shared.contains("user_id"), "Public demo_city should not be rewritten with user_id: " + shared);

        // Fail-closed: querying tenant-scoped table without tenant identity must fail
        assertThrows(IllegalArgumentException.class,
                () -> SafeSqlValidator.validateForTenant("SELECT * FROM ai_session", null));
    }
}
