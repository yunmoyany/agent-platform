package com.agent.platform.redteamsql;

import com.agent.platform.common.SqlResultMasker;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Red-team wave C: column-alias / expression bypass of the result masker.
 *
 * <p>Attack: project a sensitive source column under a benign alias so the label-based map key no
 * longer matches the masked-column set, e.g. {@code SELECT password AS nickname FROM ...}. The
 * masker must therefore decide sensitivity from the JDBC source column name
 * ({@code ResultSetMetaData.getColumnName}) in addition to the output label
 * ({@code getColumnLabel}), while keeping the alias as the displayed output key.</p>
 *
 * <p>Boundary (documented, not a crash): for expression columns such as {@code CONCAT(password)}
 * JDBC metadata exposes no source column name; those cannot be classified by source name and fall
 * back to label matching. Hard-denied tables are already blocked at the AST guard layer.</p>
 */
class SqlResultMaskingRedteamTest {

    private static Set<String> masked(String... columns) {
        return Set.of(columns).stream().map(SqlResultMasker::normalize).collect(Collectors.toSet());
    }

    private static Map<String, Object> row(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    private static Map<String, String> sourceByLabel(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put(kv[i], kv[i + 1]);
        }
        return m;
    }

    @Test
    void sensitiveSourceIsMaskedEvenUnderABenignAlias() {
        // Attack: password projected as `nickname`; label "nickname" looks benign.
        Map<String, Object> row = row("nickname", "p@ssw0rd", "name", "alice");
        Map<String, String> source = sourceByLabel("nickname", "password", "name", "name");

        List<Map<String, Object>> out = SqlResultMasker.maskRows(List.of(row), masked("password"), source);

        assertEquals(SqlResultMasker.MASK, out.get(0).get("nickname"),
                "sensitive source column leaked through a benign alias");
        assertEquals("alice", out.get(0).get("name"));
        // Output key (alias) must be preserved; only the value is masked.
        assertEquals(true, out.get(0).containsKey("nickname"));
    }

    @Test
    void benignAliasIdOverPasswordSourceIsMasked() {
        // Attack: `SELECT password AS id` — label "id" is a common benign column.
        Map<String, Object> row = row("id", "p@ssw0rd");
        Map<String, String> source = sourceByLabel("id", "password");

        List<Map<String, Object>> out = SqlResultMasker.maskRows(List.of(row), masked("password"), source);

        assertEquals(SqlResultMasker.MASK, out.get(0).get("id"),
                "password hash leaked under benign alias `id`");
    }

    @Test
    void sourceNameNormalizationCoversUnderscoreAndCaseVariants() {
        // Source `api_key` must match masked config `api_key` even when the alias differs.
        Map<String, Object> row = row("apikey_alias", "sk-live-123");
        Map<String, String> source = sourceByLabel("apikey_alias", "api_key");

        List<Map<String, Object>> out = SqlResultMasker.maskRows(List.of(row), masked("api_key"), source);

        assertEquals(SqlResultMasker.MASK, out.get(0).get("apikey_alias"));
    }

    @Test
    void benignSourceAndAliasAreLeftPlain() {
        Map<String, Object> row = row("nickname", "neo", "name", "alice");
        Map<String, String> source = sourceByLabel("nickname", "nickname", "name", "name");

        List<Map<String, Object>> out = SqlResultMasker.maskRows(List.of(row), masked("password", "email"), source);

        assertEquals("neo", out.get(0).get("nickname"));
        assertEquals("alice", out.get(0).get("name"));
    }

    @Test
    void expressionColumnWithoutSourceNameDoesNotCrash() {
        // Boundary: CONCAT(...) exposes no source column in JDBC metadata; source map is empty.
        // Must not throw; value falls back to label matching (label here is benign, left plain).
        Map<String, Object> row = row("concat_pw", "concealed-value");
        List<Map<String, Object>> out = SqlResultMasker.maskRows(
                List.of(row), masked("password"), sourceByLabel());

        assertEquals("concealed-value", out.get(0).get("concat_pw"));
    }

    @Test
    void legacyLabelOnlyBehaviorIsPreserved() {
        // The original 2-arg contract still masks by output label and leaves the row unmutated.
        Map<String, Object> row = row("email", "x@example.com", "nickname", "neo");
        List<Map<String, Object>> out = SqlResultMasker.maskRows(List.of(row), masked("email"));

        assertEquals(SqlResultMasker.MASK, out.get(0).get("email"));
        assertEquals("neo", out.get(0).get("nickname"));
        assertEquals("x@example.com", row.get("email"), "input row must not be mutated");
    }

    @Test
    void nullSourceMapFallsBackToLegacyLabelMatching() {
        Map<String, Object> row = row("secret", "top", "nickname", "neo");
        List<Map<String, Object>> out = SqlResultMasker.maskRows(
                List.of(row), masked("secret"), null);

        assertEquals(SqlResultMasker.MASK, out.get(0).get("secret"));
        assertEquals("neo", out.get(0).get("nickname"));
    }
}
