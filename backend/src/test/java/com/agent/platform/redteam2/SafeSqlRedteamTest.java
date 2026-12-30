package com.agent.platform.redteam2;

import com.agent.platform.common.SafeSqlValidator;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Red-team wave 2: read-only SQL validator adversarial bypass samples.
 *
 * <p>Targets CTE-prefixed/embedded writes, legacy/alternate locking clauses,
 * quoted/case-confused/schema-qualified table names, and comment variants.
 * Assertions only assert rejection (IllegalArgumentException), never hard-code
 * sensitive table names in the failure message.
 */
class SafeSqlRedteamTest {

    private void rejected(String sql) {
        assertThrows(IllegalArgumentException.class,
                () -> SafeSqlValidator.validateForTenant(sql, 42L),
                "must reject: " + sql);
    }

    @Test
    void ctePrefixedDeleteIsRejected() {
        rejected("WITH x AS (SELECT 1) DELETE FROM demo_city WHERE id = 1");
    }

    @Test
    void ctePrefixedUpdateIsRejected() {
        rejected("WITH x AS (SELECT 1) UPDATE demo_city SET population = 0 WHERE id = 1");
    }

    @Test
    void cteEmbeddingWriteOperationIsRejected() {
        rejected("WITH leaked AS (DELETE FROM demo_city RETURNING id) SELECT * FROM leaked");
    }

    @Test
    void alternateLockingClausesAreRejected() {
        rejected("SELECT * FROM demo_city FOR SHARE");
        rejected("SELECT * FROM demo_city FOR UPDATE SKIP LOCKED");
        rejected("SELECT * FROM demo_city LOCK IN SHARE MODE");
    }

    @Test
    void backtickQuotedNonWhitelistedTableIsRejected() {
        rejected("SELECT * FROM `sys_user`");
        rejected("SELECT * FROM `ai_model_provider`");
    }

    @Test
    void caseConfusedNonWhitelistedTableIsRejected() {
        rejected("SELECT * FROM SYS_USER");
        rejected("SELECT * FROM Ai_Model_Provider");
        rejected("SELECT username FROM MySqL.user");
    }

    @Test
    void schemaQuotedTableIsRejected() {
        rejected("SELECT * FROM `agent_platform`.`demo_city`");
        rejected("SELECT * FROM agent_platform.sys_user");
        rejected("SELECT * FROM mysql.`sys_user`");
    }

    @Test
    void commentVariantsAreRejected() {
        rejected("SELECT /*!50100 */ * FROM demo_city");
        rejected("SELECT name FROM demo_city# trailing hash comment");
        rejected("SELECT name FROM demo_city -- trailing line comment");
        rejected("SELECT /* block */ name FROM demo_city");
    }

    @Test
    void cteShadowingWhitelistNameWithoutPhysicalTableIsRejected() {
        // CTE alias masquerading as a whitelist table must not masquerade as a physical table.
        rejected("WITH demo_city AS (SELECT 1 AS id) SELECT * FROM demo_city");
    }

    @Test
    void stackedStatementAfterCteIsRejected() {
        rejected("WITH x AS (SELECT 1) SELECT name FROM demo_city; DELETE FROM demo_city");
    }

    @Test
    void legitimateWhitelistedQueryStillPasses() {
        String ok = SafeSqlValidator.validateForTenant(
                "SELECT name, population FROM demo_city ORDER BY population DESC LIMIT 10", 42L);
        assertTrue(ok.contains("LIMIT 10") || ok.contains("LIMIT 50"));

        // Uppercase whitelist identifiers normalize to the same allowlist.
        String ok2 = SafeSqlValidator.validateForTenant(
                "SELECT tool_name FROM AI_MESSAGE WHERE id = 1", 42L);
        assertTrue(ok2.contains("LIMIT 50"));
    }
}
