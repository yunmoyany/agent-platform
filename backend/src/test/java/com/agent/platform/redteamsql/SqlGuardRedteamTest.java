package com.agent.platform.redteamsql;

import com.agent.platform.common.SqlResultMasker;
import com.agent.platform.common.SqlToolTableGuard;
import com.agent.platform.common.SafeSqlValidator;
import com.agent.platform.config.SqlToolProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Red-team wave C: locking-read bypass, CTE-hidden sensitive tables, Unicode/whitespace evasion,
 * and deep-nesting / recursive-CTE DoS resilience for the read-only SQL guardrails.
 *
 * <p>Assertions focus on the public contract: violations must surface as
 * {@link IllegalArgumentException} (or another graceful business exception) — never as an
 * escaped {@link StackOverflowError} that kills the tool thread. Legitimate whitelist queries and
 * string literals containing Unicode must keep working.</p>
 */
@Timeout(value = 20)
class SqlGuardRedteamTest {

    private static final Set<String> ALLOWED = SqlToolProperties.DEFAULT_ALLOWED_TABLES.stream()
            .map(SqlResultMasker::normalize)
            .collect(Collectors.toSet());

    private void rejectedValidator(String sql) {
        assertThrows(IllegalArgumentException.class,
                () -> SafeSqlValidator.validateForTenant(sql, 42L),
                "validator must reject: " + sql);
    }

    private void rejectedGuard(String sql) {
        assertThrows(IllegalArgumentException.class,
                () -> SqlToolTableGuard.checkAllowed(sql, ALLOWED),
                "table guard must reject: " + sql);
    }

    // ---------- 1. Locking reads must be rejected at both guard layers ----------

    @Test
    void lockingReadClausesAreRejected() {
        rejectedValidator("SELECT * FROM demo_city FOR UPDATE");
        rejectedValidator("SELECT * FROM demo_city FOR SHARE");
        rejectedValidator("SELECT * FROM demo_city LOCK IN SHARE MODE");
        rejectedValidator("SELECT * FROM demo_city FOR UPDATE SKIP LOCKED");
    }

    // ---------- 2. CTE-hidden hard-denied tables must be detected through the CTE ----------

    @Test
    void cteHidingSensitiveTableIsRejectedByValidatorAndGuard() {
        rejectedValidator("WITH a AS (SELECT * FROM sys_user) SELECT * FROM a");
        rejectedGuard("WITH a AS (SELECT * FROM sys_user) SELECT * FROM a");
        rejectedGuard("WITH a AS (SELECT api_key_enc FROM ai_model_provider) SELECT * FROM a");
    }

    @Test
    void nestedCteChainingToDeniedTableIsRejected() {
        rejectedGuard("WITH x AS (SELECT * FROM sys_user), y AS (SELECT * FROM x) SELECT * FROM y");
        rejectedGuard("WITH base AS (SELECT * FROM ai_model_provider), "
                + "shadow AS (SELECT * FROM base) SELECT * FROM shadow");
    }

    // ---------- 3. Unicode / special whitespace: literals stay legal, outside markers stay blocked ----------

    @Test
    void unicodeInsideStringLiteralIsPreservedAndAccepted() {
        // NBSP U+00A0, zero-width space U+200B, BOM U+FEFF, full-width semicolon inside a literal:
        // all are ordinary data and must not be mistaken for separators/comments.
        String sql = "SELECT name FROM demo_city WHERE name = 'A B​﻿全角；分号;合规'";
        String out = SafeSqlValidator.validateAndNormalize(sql);
        assertTrue(out.contains("全角"), "Unicode literal must be preserved: " + out);
        assertTrue(out.contains("合规"), "Unicode literal must be preserved: " + out);
    }

    @Test
    void commentMarkersOutsideQuotesStillRejectedWithWhitespacePadding() {
        rejectedValidator("SELECT name FROM demo_city --​ trailing");
        rejectedValidator("SELECT name FROM demo_city # trailing");
        rejectedValidator("SELECT name FROM demo_city/*block*/");
    }

    @Test
    void bomPrefixedStatementFailsClosedGracefully() {
        // A leading BOM must not slip through as a valid statement; parse failure must be wrapped
        // into a business exception, not an escaped parser error.
        assertThrows(IllegalArgumentException.class,
                () -> SafeSqlValidator.validateAndNormalize("﻿SELECT name FROM demo_city"));
    }

    // ---------- 4. Deep nesting / recursive CTE: graceful rejection, no StackOverflowError ----------

    @Test
    void deepParenNestingDoesNotEscapeStackOverflowError() {
        String deep = "SELECT name FROM demo_city WHERE id IN ("
                + "(".repeat(2000) + "1" + ")".repeat(2000) + ")";
        try {
            SafeSqlValidator.validateAndNormalize(deep);
            // Acceptable outcome: either rejected gracefully, or normalized within safe bounds.
        } catch (IllegalArgumentException expected) {
            // graceful business rejection is the preferred outcome
        }
    }

    @Test
    void recursiveCteIsRejectedGracefullyWithoutSoe() {
        // A recursive CTE over a CTE alias has no physical whitelist table; it must fail closed,
        // and the recursive self-reference must not drive the visitor into a StackOverflowError.
        assertThrows(IllegalArgumentException.class,
                () -> SafeSqlValidator.validateAndNormalize(
                        "WITH RECURSIVE r(id) AS (SELECT 1 UNION ALL SELECT id + 1 FROM r WHERE id < 5) "
                                + "SELECT * FROM r"));
    }

    // ---------- Positive guard: legitimate whitelist CTE still passes ----------

    @Test
    void legitimateWhitelistCteStillPassesGuard() {
        assertDoesNotThrow(() -> SqlToolTableGuard.checkAllowed(
                "WITH recent AS (SELECT id FROM ai_session) SELECT * FROM recent", ALLOWED));
    }
}
