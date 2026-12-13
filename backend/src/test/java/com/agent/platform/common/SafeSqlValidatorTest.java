package com.agent.platform.common;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SafeSqlValidatorTest {

    @Test
    void shouldAllowWhitelistedSelectAndEnforceLimit() {
        String s1 = SafeSqlValidator.validateAndNormalize("SELECT name, population FROM demo_city ORDER BY population DESC");
        assertTrue(s1.endsWith("LIMIT 50"));

        String s2 = SafeSqlValidator.validateAndNormalize("SELECT tool_name, COUNT(*) FROM ai_tool_log GROUP BY tool_name LIMIT 1000;");
        assertTrue(s2.contains("LIMIT 50"));
        assertFalse(s2.contains(";"));
    }

    @Test
    void shouldBlockMutationsSensitiveTablesAndInjections() {
        assertThrows(IllegalArgumentException.class,
                () -> SafeSqlValidator.validateAndNormalize("DELETE FROM ai_session WHERE id = 1"));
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
}
