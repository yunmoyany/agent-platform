package com.agent.platform.common;

import com.agent.platform.config.SqlToolProperties;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Pure AST tests for the second-layer {@link SqlToolTableGuard}: dynamic allowlist enforcement,
 * hard-deny sensitive tables (schema prefix / backtick / case evasion attempts), and CTE handling.
 */
class SqlToolTableGuardTest {

    private static final Set<String> DEFAULT_ALLOWED = SqlToolProperties.DEFAULT_ALLOWED_TABLES
            .stream().map(SqlResultMasker::normalize).collect(Collectors.toSet());

    @Test
    void allowedSingleTableSelectPasses() {
        assertDoesNotThrow(() -> SqlToolTableGuard.checkAllowed(
                "SELECT id, name FROM demo_city WHERE id = 1", DEFAULT_ALLOWED));
    }

    @Test
    void joinOfTwoAllowedTablesPasses() {
        assertDoesNotThrow(() -> SqlToolTableGuard.checkAllowed(
                "SELECT a.id, b.role FROM ai_session a JOIN ai_message b ON a.id = b.session_id",
                DEFAULT_ALLOWED));
    }

    @Test
    void allowedSubqueryPasses() {
        assertDoesNotThrow(() -> SqlToolTableGuard.checkAllowed(
                "SELECT tool_name FROM ai_tool_log WHERE tool_name IN "
                        + "(SELECT tool_name FROM ai_tool_log WHERE status = 'ok')",
                DEFAULT_ALLOWED));
    }

    @Test
    void cteOverAllowedTablePasses() {
        assertDoesNotThrow(() -> SqlToolTableGuard.checkAllowed(
                "WITH recent AS (SELECT id FROM ai_session) SELECT * FROM recent",
                DEFAULT_ALLOWED));
    }

    @Test
    void hardDeniedSysUserIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> SqlToolTableGuard.checkAllowed(
                "SELECT * FROM sys_user", DEFAULT_ALLOWED));
    }

    @Test
    void hardDeniedModelProviderIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> SqlToolTableGuard.checkAllowed(
                "SELECT * FROM ai_model_provider", DEFAULT_ALLOWED));
    }

    @Test
    void schemaQualifiedSensitiveTableIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> SqlToolTableGuard.checkAllowed(
                "SELECT * FROM agent_platform.sys_user", DEFAULT_ALLOWED));
    }

    @Test
    void backtickAndUppercaseSensitiveTableIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> SqlToolTableGuard.checkAllowed(
                "SELECT * FROM `SYS_USER`", DEFAULT_ALLOWED));
    }

    @Test
    void unknownTableOutsideAllowlistIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> SqlToolTableGuard.checkAllowed(
                "SELECT * FROM ai_chunk", DEFAULT_ALLOWED));
    }

    @Test
    void hardDenyWinsEvenIfOperatorMisListsTheTableInAllowlist() {
        // An operator mis-configures sys_user as allowed; the hard-deny set must still block it.
        Set<String> misConfigured = Set.of(
                SqlResultMasker.normalize("sys_user"),
                SqlResultMasker.normalize("demo_city"));
        assertThrows(IllegalArgumentException.class, () -> SqlToolTableGuard.checkAllowed(
                "SELECT * FROM sys_user", misConfigured));
        assertThrows(IllegalArgumentException.class, () -> SqlToolTableGuard.checkAllowed(
                "SELECT * FROM ai_model_provider", misConfigured));
    }

    @Test
    void narrowedDynamicAllowlistRejectsOtherWhitelistedTables() {
        Set<String> onlyCity = Set.of(SqlResultMasker.normalize("demo_city"));
        assertThrows(IllegalArgumentException.class, () -> SqlToolTableGuard.checkAllowed(
                "SELECT tool_name FROM ai_tool_log", onlyCity));
        assertDoesNotThrow(() -> SqlToolTableGuard.checkAllowed(
                "SELECT name FROM demo_city", onlyCity));
    }

    @Test
    void malformedSqlFailsClosed() {
        assertThrows(IllegalArgumentException.class, () -> SqlToolTableGuard.checkAllowed(
                "SELECT FROM WHERE", DEFAULT_ALLOWED));
    }

    @Test
    void nonSelectStatementIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> SqlToolTableGuard.checkAllowed(
                "DELETE FROM demo_city", DEFAULT_ALLOWED));
    }
}
