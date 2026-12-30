package com.agent.platform.grantguard;

import com.agent.platform.common.SafeSqlValidator;
import com.agent.platform.common.SqlToolTableGuard;
import com.agent.platform.config.SqlToolProperties;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Incremental coverage for the dynamic allowlist path: a {@link SqlToolProperties} instance
 * configured with a narrowed / custom table set must drive {@link SqlToolTableGuard}, and the
 * hard-deny set must not be bypassed by putting a sensitive table into the custom allowlist.
 */
class SqlToolPropertiesDynamicGuardTest {

    private static SqlToolProperties propsWith(String... tables) {
        SqlToolProperties props = new SqlToolProperties();
        props.setAllowedTables(List.of(tables));
        return props;
    }

    @Test
    void defaultPropertiesGuardSetMatchesValidatorAllowlist() {
        SqlToolProperties props = new SqlToolProperties();
        Set<String> expected = SafeSqlValidator.ALLOWED_TABLES.stream()
                .map(t -> t.replace("_", "").toLowerCase())
                .collect(Collectors.toSet());
        assertEquals(expected, props.normalizedAllowedTables());
    }

    @Test
    void narrowedAllowlistViaPropertiesPassesOnlyListedTable() {
        SqlToolProperties props = propsWith("demo_city");
        Set<String> allowed = props.normalizedAllowedTables();

        assertDoesNotThrow(() -> SqlToolTableGuard.checkAllowed(
                "SELECT name, population FROM demo_city WHERE id = 1", allowed));
        assertThrows(IllegalArgumentException.class, () -> SqlToolTableGuard.checkAllowed(
                "SELECT tool_name FROM ai_tool_log", allowed));
    }

    @Test
    void customAllowlistWithNonDefaultTablePassesItAndRejectsOthers() {
        SqlToolProperties props = propsWith("ai_chunk");
        Set<String> allowed = props.normalizedAllowedTables();

        assertDoesNotThrow(() -> SqlToolTableGuard.checkAllowed(
                "SELECT content FROM ai_chunk WHERE id = 1", allowed));
        assertThrows(IllegalArgumentException.class, () -> SqlToolTableGuard.checkAllowed(
                "SELECT name FROM demo_city", allowed));
    }

    @Test
    void hardDeniedTableStillRejectedWhenMisConfiguredInProperties() {
        // Operator mis-configures the sensitive tables through every allowed spelling variant;
        // the hard-deny set must win over the dynamic allowlist in every case.
        SqlToolProperties props = propsWith(
                "sys_user", "agent_platform.sys_user", "`ai_model_provider`", "AI_MODEL_PROVIDER");
        Set<String> allowed = props.normalizedAllowedTables();

        assertThrows(IllegalArgumentException.class, () -> SqlToolTableGuard.checkAllowed(
                "SELECT * FROM sys_user", allowed));
        assertThrows(IllegalArgumentException.class, () -> SqlToolTableGuard.checkAllowed(
                "SELECT * FROM agent_platform.sys_user", allowed));
        assertThrows(IllegalArgumentException.class, () -> SqlToolTableGuard.checkAllowed(
                "SELECT * FROM ai_model_provider", allowed));
        assertThrows(IllegalArgumentException.class, () -> SqlToolTableGuard.checkAllowed(
                "SELECT * FROM `AI_MODEL_PROVIDER`", allowed));
    }

    @Test
    void propertiesNormalizationMatchesGuardNaming() {
        SqlToolProperties props = propsWith("AI_Tool_Log", "demo_city");
        Set<String> allowed = props.normalizedAllowedTables();
        assertEquals(Set.of("aitoollog", "democity"), allowed);

        assertDoesNotThrow(() -> SqlToolTableGuard.checkAllowed(
                "SELECT tool_name FROM ai_tool_log", allowed));
        assertThrows(IllegalArgumentException.class, () -> SqlToolTableGuard.checkAllowed(
                "SELECT id FROM ai_session", allowed));
    }
}
