package com.agent.platform.tool;

import com.agent.platform.common.SafeSqlValidator;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies the MySQL read-only grant scripts stay in lock-step with the AST allowlist in
 * {@link SafeSqlValidator}: the granted table set must equal {@code ALLOWED_TABLES}, and no
 * sensitive table or wildcard ({@code *}) may be granted.
 */
class ReadOnlyGrantScriptTest {

    private static final Pattern GRANT_SELECT = Pattern.compile(
            "GRANT\\s+SELECT\\s+ON\\s+([\\w`]+)\\.([\\w`]+)", Pattern.CASE_INSENSITIVE);

    private static final List<Path> SCRIPTS = List.of(
            Path.of("..", "ops", "mysql", "init", "01-readonly-user.sql"),
            Path.of("..", "ops", "mysql", "provision-readonly-user.sql"));

    /** Tables that must never be reachable through the Text-to-SQL read-only account. */
    private static final Set<String> FORBIDDEN_TABLES = Set.of(
            "sys_user", "ai_model_provider", "ai_chunk", "ai_mcp_server",
            "ai_approval_request", "ai_eval_dataset", "ai_eval_case");

    @Test
    void grantScriptsMatchWhitelistExactly() throws Exception {
        for (Path script : SCRIPTS) {
            Set<String> granted = grantedTables(script);
            assertEquals(SafeSqlValidator.ALLOWED_TABLES, granted,
                    "授权表集合与 SafeSqlValidator.ALLOWED_TABLES 不一致: " + script);
        }
    }

    @Test
    void scriptsMustNotGrantSensitiveOrWildcardTables() throws Exception {
        for (Path script : SCRIPTS) {
            String sql = Files.readString(script);
            Matcher matcher = GRANT_SELECT.matcher(sql);
            while (matcher.find()) {
                String table = matcher.group(2).replace("`", "").toLowerCase(Locale.ROOT);
                assertNotEquals("*", table, "禁止全表/全库 SELECT 授权: " + script);
                assertFalse(FORBIDDEN_TABLES.contains(table),
                        "敏感表不得被只读账号访问: " + table + " in " + script);
            }
        }
    }

    private Set<String> grantedTables(Path script) throws Exception {
        String sql = Files.readString(script);
        Matcher matcher = GRANT_SELECT.matcher(sql);
        Set<String> tables = new HashSet<>();
        while (matcher.find()) {
            tables.add(matcher.group(2).replace("`", "").toLowerCase(Locale.ROOT));
        }
        assertFalse(tables.isEmpty(), "未解析到任何 GRANT SELECT: " + script);
        return tables;
    }
}
