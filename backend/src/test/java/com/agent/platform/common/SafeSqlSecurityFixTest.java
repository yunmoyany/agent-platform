package com.agent.platform.common;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for SQL guardrail hardening: nested-subquery LIMIT/OFFSET caps, schema-qualified
 * function blocklist, and tenant isolation across UNION / self-join / EXISTS subqueries.
 */
class SafeSqlSecurityFixTest {

    @Test
    void rejectsOversizedOffsetInDerivedTable() {
        assertThrows(IllegalArgumentException.class,
                () -> SafeSqlValidator.validateForTenant(
                        "SELECT s.id FROM ai_session s JOIN " +
                                "(SELECT session_id FROM ai_message LIMIT 100000 OFFSET 999999) m ON s.id = m.session_id",
                        7L));
    }

    @Test
    void clampsNestedSubqueryLimitToFifty() {
        String sql = SafeSqlValidator.validateForTenant(
                "SELECT (SELECT COUNT(*) FROM ai_message LIMIT 1000) FROM ai_session", 7L);
        assertTrue(sql.contains("LIMIT 50"), "Expected nested LIMIT clamped to 50, got: " + sql);
    }

    @Test
    void injectsTenantPredicateIntoEveryUnionBranch() {
        String sql = SafeSqlValidator.validateForTenant(
                "SELECT id FROM ai_session UNION SELECT id FROM ai_message", 7L);
        assertTrue(sql.contains("ai_session.user_id = 7"), "Missing session predicate: " + sql);
        assertTrue(sql.contains("ai_message.user_id = 7"), "Missing message predicate: " + sql);
    }

    @Test
    void blocksSchemaQualifiedForbiddenFunction() {
        assertThrows(IllegalArgumentException.class,
                () -> SafeSqlValidator.validateAndNormalize("SELECT mysql.sleep(1) FROM demo_city"));
        assertThrows(IllegalArgumentException.class,
                () -> SafeSqlValidator.validateAndNormalize("SELECT `SLEEP`(2) FROM demo_city"));
    }

    @Test
    void isolatesSelfJoinWithBothAliases() {
        String sql = SafeSqlValidator.validateForTenant(
                "SELECT a.id FROM ai_session a JOIN ai_session b ON a.id = b.id", 9L);
        assertTrue(sql.contains("a.user_id = 9"), "Missing alias-a predicate: " + sql);
        assertTrue(sql.contains("b.user_id = 9"), "Missing alias-b predicate: " + sql);
    }

    @Test
    void isolatesExistsSubquery() {
        String sql = SafeSqlValidator.validateForTenant(
                "SELECT s.title FROM ai_session s WHERE EXISTS " +
                        "(SELECT 1 FROM ai_message m WHERE m.session_id = s.id)", 11L);
        assertTrue(sql.contains("s.user_id = 11"), "Missing outer session predicate: " + sql);
        assertTrue(sql.contains("m.user_id = 11"), "Missing subquery message predicate: " + sql);
    }
}
