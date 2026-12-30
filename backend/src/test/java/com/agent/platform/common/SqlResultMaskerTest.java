package com.agent.platform.common;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link SqlResultMasker}: sensitive-column masking by normalized column name,
 * non-sensitive columns left untouched, null handling, and multi-row / {@code SELECT *} shapes.
 */
class SqlResultMaskerTest {

    private static Set<String> masked(String... columns) {
        return Set.of(columns).stream().map(SqlResultMasker::normalize)
                .collect(java.util.stream.Collectors.toSet());
    }

    @Test
    void masksSensitiveColumnAndKeepsOthers() {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", 1);
        row.put("password", "p@ssw0rd");
        row.put("name", "alice");

        List<Map<String, Object>> out = SqlResultMasker.maskRows(List.of(row), masked("password"));

        assertEquals(1, out.size());
        assertEquals(1, out.get(0).get("id"));
        assertEquals(SqlResultMasker.MASK, out.get(0).get("password"));
        assertEquals("alice", out.get(0).get("name"));
        // Input row must not be mutated.
        assertEquals("p@ssw0rd", row.get("password"));
    }

    @Test
    void matchesCaseUnderscoreAndHyphenVariants() {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("APIKEY", "k1");
        row.put("apiKey", "k2");
        row.put("api-key", "k3");
        row.put("username", "bob");

        List<Map<String, Object>> out = SqlResultMasker.maskRows(List.of(row), masked("api_key"));

        Map<String, Object> masked = out.get(0);
        assertEquals(SqlResultMasker.MASK, masked.get("APIKEY"));
        assertEquals(SqlResultMasker.MASK, masked.get("apiKey"));
        assertEquals(SqlResultMasker.MASK, masked.get("api-key"));
        assertEquals("bob", masked.get("username"));
    }

    @Test
    void masksNullValueOnSensitiveColumn() {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("email", null);
        row.put("nickname", "neo");

        List<Map<String, Object>> out = SqlResultMasker.maskRows(List.of(row), masked("email"));

        assertEquals(SqlResultMasker.MASK, out.get(0).get("email"));
        assertEquals("neo", out.get(0).get("nickname"));
    }

    @Test
    void nullOnNonSensitiveColumnStaysNull() {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("phone", "13800000000");
        row.put("remark", null);

        List<Map<String, Object>> out = SqlResultMasker.maskRows(List.of(row), masked("phone"));

        assertNull(out.get(0).get("remark"));
        assertEquals(SqlResultMasker.MASK, out.get(0).get("phone"));
    }

    @Test
    void masksEveryRowInMultiResultSet() {
        List<Map<String, Object>> rows = new ArrayList<>();
        rows.add(Map.of("token", "t1", "v", "a"));
        rows.add(Map.of("token", "t2", "v", "b"));

        List<Map<String, Object>> out = SqlResultMasker.maskRows(rows, masked("token"));

        assertEquals(2, out.size());
        assertEquals(SqlResultMasker.MASK, out.get(0).get("token"));
        assertEquals(SqlResultMasker.MASK, out.get(1).get("token"));
        assertEquals("a", out.get(0).get("v"));
        assertEquals("b", out.get(1).get("v"));
    }

    @Test
    void emptyOrNullInputIsReturnedSafely() {
        assertTrue(SqlResultMasker.maskRows(null, masked("password")).isEmpty());
        assertTrue(SqlResultMasker.maskRows(List.of(), masked("password")).isEmpty());

        List<Map<String, Object>> rows = List.of(Map.of("a", 1));
        assertEquals(rows, SqlResultMasker.maskRows(rows, null));
        assertEquals(rows, SqlResultMasker.maskRows(rows, Set.of()));
    }

    @Test
    void starQueryIsMaskedByColumnName() {
        // A SELECT * result arrives as concrete column names; masking applies by name regardless of
        // how the columns were projected.
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", 9);
        row.put("secret", "top-secret");
        row.put("email", "x@example.com");

        List<Map<String, Object>> out = SqlResultMasker.maskRows(
                List.of(row), masked("secret", "email"));

        assertEquals(9, out.get(0).get("id"));
        assertEquals(SqlResultMasker.MASK, out.get(0).get("secret"));
        assertEquals(SqlResultMasker.MASK, out.get(0).get("email"));
    }
}
