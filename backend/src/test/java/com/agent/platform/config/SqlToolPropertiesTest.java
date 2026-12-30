package com.agent.platform.config;

import com.agent.platform.common.SqlResultMasker;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for the hardened SQL-tool property defaults and the clamped safe query timeout.
 */
class SqlToolPropertiesTest {

    @Test
    void defaultsMatchTheEightStaticAnalysisTables() {
        SqlToolProperties props = new SqlToolProperties();
        assertEquals(SqlToolProperties.DEFAULT_ALLOWED_TABLES, props.getAllowedTables());
        assertEquals(8, props.getAllowedTables().size());
        assertEquals(SqlToolProperties.DEFAULT_MASKED_COLUMNS, props.getMaskedColumns());
        assertEquals(12, props.getMaskedColumns().size());
        assertEquals(2000L, props.getSlowQueryMs());
    }

    @Test
    void safeQueryTimeoutClampsMissingZeroNegativeAndOversizedValues() {
        SqlToolProperties props = new SqlToolProperties();

        props.setQueryTimeoutSeconds(5);
        assertEquals(5, props.safeQueryTimeoutSeconds());

        props.setQueryTimeoutSeconds(0);
        assertEquals(SqlToolProperties.DEFAULT_QUERY_TIMEOUT_SECONDS, props.safeQueryTimeoutSeconds());

        props.setQueryTimeoutSeconds(-3);
        assertEquals(SqlToolProperties.DEFAULT_QUERY_TIMEOUT_SECONDS, props.safeQueryTimeoutSeconds());

        props.setQueryTimeoutSeconds(1);
        assertEquals(1, props.safeQueryTimeoutSeconds());

        props.setQueryTimeoutSeconds(30);
        assertEquals(30, props.safeQueryTimeoutSeconds());

        props.setQueryTimeoutSeconds(45);
        assertEquals(SqlToolProperties.MAX_QUERY_TIMEOUT_SECONDS, props.safeQueryTimeoutSeconds());
    }

    @Test
    void maskedColumnsAreNormalizedForCaseUnderscoreAndHyphen() {
        SqlToolProperties props = new SqlToolProperties();
        Set<String> masked = props.normalizedMaskedColumns();

        assertTrue(masked.contains("apikey"));
        assertTrue(masked.contains("password"));
        assertTrue(masked.contains("accesskey"));

        // Lookup by a differently cased / punctuated column name must still hit the set.
        assertTrue(masked.contains(SqlResultMasker.normalize("API-Key")));
        assertTrue(masked.contains(SqlResultMasker.normalize("Api_Key")));
    }

    @Test
    void allowedTablesAreNormalizedCaseInsensitive() {
        SqlToolProperties props = new SqlToolProperties();
        props.setAllowedTables(List.of("AI_Tool_Log", "demo_city"));
        Set<String> allowed = props.normalizedAllowedTables();

        assertTrue(allowed.contains("aitoollog"));
        assertTrue(allowed.contains("democity"));
    }
}
