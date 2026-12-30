package com.agent.platform.grantguard;

import com.agent.platform.common.SafeSqlValidator;
import com.agent.platform.common.SqlToolTableGuard;
import com.agent.platform.config.SqlToolProperties;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Cross-layer consistency guard between the read-only MySQL grant scripts, the AST static
 * allowlist ({@link SafeSqlValidator}), the dynamic default allowlist ({@link SqlToolProperties})
 * and the default value in {@code application.yml}.
 *
 * <p>Pure static parsing + reflection, no database connection. Catches drift such as:
 * <ul>
 *   <li>an allowlisted table the DB account was never granted SELECT on (queries would fail);
 *   <li>a table granted to the read-only account but missing from the application allowlist;
 *   <li>a write/wildcard privilege leaking into a GRANT statement;
 *   <li>a hard-denied table ({@code sys_user} / {@code ai_model_provider}) appearing in any allowlist;
 *   <li>the compose init mount pointing at a script directory that does not exist on disk.
 * </ul>
 */
class GrantWhitelistConsistencyTest {

    private static final Pattern GRANT_TARGET = Pattern.compile(
            "GRANT\\s+SELECT\\s+ON\\s+([\\w`.]+(?:\\.[\\w`*]+)?)",
            Pattern.CASE_INSENSITIVE);

    private static String tableTarget(String raw) {
        int dot = raw.lastIndexOf('.');
        String table = dot >= 0 ? raw.substring(dot + 1) : raw;
        return table.replace("`", "").toLowerCase(Locale.ROOT);
    }

    private static final Pattern GRANT_LINE = Pattern.compile(
            "^\\s*GRANT\\s+(.+?)\\s+ON\\s+", Pattern.CASE_INSENSITIVE);

    /**
     * Operational grant on a stored routine (PROCEDURE/FUNCTION), e.g. granting the app account
     * EXECUTE on the backfill routine. These are not privilege grants to the read-only account
     * and are excluded from the SELECT-only / table-target assertions below.
     */
    private static final Pattern ROUTINE_GRANT_LINE = Pattern.compile(
            "^\\s*GRANT\\s+.+?\\s+ON\\s+(?:PROCEDURE|FUNCTION)\\b", Pattern.CASE_INSENSITIVE);

    private static final Pattern CREATE_USER_IF_NOT_EXISTS = Pattern.compile(
            "CREATE\\s+USER\\s+IF\\s+NOT\\s+EXISTS", Pattern.CASE_INSENSITIVE);

    private static final Pattern IDENTIFIED_BY = Pattern.compile(
            "IDENTIFIED\\s+BY\\s+'([^']+)'", Pattern.CASE_INSENSITIVE);

    private static final Pattern YML_ALLOWED_TABLES = Pattern.compile(
            "allowed-tables:\\s*\\$\\{[^:]+:([^}]+)}");

    private static final Pattern COMPOSE_MOUNT = Pattern.compile(
            "^\\s*-\\s+(\\./[\\w./-]+):/docker-entrypoint-initdb\\.d", Pattern.CASE_INSENSITIVE);

    /** Sensitive tables that must never be reachable through the read-only SQL tool. */
    private static final Set<String> HARD_DENIED = SqlToolTableGuard.HARD_DENIED_TABLES;

    private static final List<Path> GRANT_SCRIPTS = List.of(
            Path.of("ops", "mysql", "init", "01-readonly-user.sql"),
            Path.of("ops", "mysql", "provision-readonly-user.sql"));

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private static Path repoRoot() {
        Path dir = Path.of("").toAbsolutePath();
        while (dir != null) {
            if (Files.isRegularFile(dir.resolve(GRANT_SCRIPTS.get(0)))) {
                return dir;
            }
            dir = dir.getParent();
        }
        return Path.of("..").toAbsolutePath();
    }

    private static String read(Path rel) throws IOException {
        return Files.readString(repoRoot().resolve(rel), StandardCharsets.UTF_8);
    }

    private static String stripLineComments(String sql) {
        StringBuilder out = new StringBuilder();
        for (String line : sql.split("\\r?\\n")) {
            int idx = line.indexOf("--");
            out.append(idx >= 0 ? line.substring(0, idx) : line).append('\n');
        }
        return out.toString();
    }

    private static Set<String> parseGrantedTables(String sql) {
        Set<String> tables = new LinkedHashSet<>();
        Matcher m = GRANT_TARGET.matcher(stripLineComments(sql));
        while (m.find()) {
            String table = tableTarget(m.group(1));
            if (!table.isBlank()) {
                tables.add(table);
            }
        }
        return tables;
    }

    private static Set<String> normalized(Set<String> raw) {
        return raw.stream()
                .map(t -> t.replace("`", "").replace("_", "").replace("-", "").replace(" ", "")
                        .trim().toLowerCase(Locale.ROOT))
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    private static Set<String> ymlDefaultAllowedTables() throws IOException {
        String yml = Files.readString(repoRoot().resolve("backend/src/main/resources/application.yml"),
                StandardCharsets.UTF_8);
        Matcher m = YML_ALLOWED_TABLES.matcher(yml);
        assertTrue(m.find(), "application.yml 未找到 allowed-tables 默认配置");
        Set<String> out = new LinkedHashSet<>();
        for (String t : m.group(1).split(",")) {
            out.add(t.trim().toLowerCase(Locale.ROOT));
        }
        return out;
    }

    // ------------------------------------------------------------------
    // Consistency assertions
    // ------------------------------------------------------------------

    @Test
    void grantScriptsMatchValidatorPropertiesAndYmlDefaultsExactly() throws IOException {
        Set<String> validatorTables = SafeSqlValidator.ALLOWED_TABLES.stream()
                .map(t -> t.toLowerCase(Locale.ROOT)).collect(Collectors.toCollection(LinkedHashSet::new));
        Set<String> propertiesTables = SqlToolProperties.DEFAULT_ALLOWED_TABLES.stream()
                .map(t -> t.toLowerCase(Locale.ROOT)).collect(Collectors.toCollection(LinkedHashSet::new));
        Set<String> ymlTables = ymlDefaultAllowedTables();

        // Three static sources must agree before the DB scripts are even considered.
        assertEquals(validatorTables, propertiesTables,
                "SafeSqlValidator.ALLOWED_TABLES 与 SqlToolProperties 默认白名单不一致");
        assertEquals(validatorTables, ymlTables,
                "application.yml allowed-tables 默认值与 SafeSqlValidator.ALLOWED_TABLES 不一致");

        for (Path script : GRANT_SCRIPTS) {
            Set<String> granted = parseGrantedTables(read(script));
            assertFalse(granted.isEmpty(), "未解析到任何 GRANT SELECT: " + script);
            assertEquals(validatorTables, granted,
                    "授权脚本表集合与应用白名单不一致: " + script);
        }
    }

    @Test
    void hardDeniedTablesAreAbsentFromEveryAllowlistAndGrant() throws IOException {
        Set<String> validatorTables = SafeSqlValidator.ALLOWED_TABLES;
        Set<String> propertiesTables = new LinkedHashSet<>(SqlToolProperties.DEFAULT_ALLOWED_TABLES);
        Set<String> ymlTables = ymlDefaultAllowedTables();

        for (String hardDenied : HARD_DENIED) {
            assertFalse(validatorTables.contains(hardDenied),
                    "硬禁表 " + hardDenied + " 不得出现在 SafeSqlValidator.ALLOWED_TABLES");
            assertFalse(propertiesTables.contains(hardDenied),
                    "硬禁表 " + hardDenied + " 不得出现在 SqlToolProperties 默认白名单");
            assertFalse(ymlTables.contains(hardDenied),
                    "硬禁表 " + hardDenied + " 不得出现在 application.yml 默认白名单");
            for (Path script : GRANT_SCRIPTS) {
                assertFalse(parseGrantedTables(read(script)).contains(hardDenied),
                        "硬禁表 " + hardDenied + " 不得被只读账号授权: " + script);
            }
        }

        // The hard-deny set must be exactly the two sensitive production tables.
        assertEquals(Set.of("sys_user", "ai_model_provider"), HARD_DENIED);
    }

    @Test
    void tenantScopedTablesAreSubsetOfAllowedTables() {
        // Production design: every tenant-scoped table the validator rewrites must be reachable
        // through the allowlist; demo_city is the only allowed but non-tenant-scoped demo table.
        assertTrue(SafeSqlValidator.ALLOWED_TABLES.containsAll(SafeSqlValidator.TENANT_SCOPED_TABLES),
                "TENANT_SCOPED_TABLES 必须是 ALLOWED_TABLES 的子集");
        assertTrue(SafeSqlValidator.ALLOWED_TABLES.contains("demo_city"));
    }

    @Test
    void grantPrivilegesAreSelectOnlyAndNoWildcard() throws IOException {
        Set<String> forbiddenPrivileges = Set.of("INSERT", "UPDATE", "DELETE", "CREATE", "ALTER",
                "DROP", "ALL PRIVILEGES", "GRANT OPTION", "REFERENCES", "INDEX");
        for (Path script : GRANT_SCRIPTS) {
            String sql = read(script);
            for (String line : sql.split("\\r?\\n")) {
                Matcher grantLine = GRANT_LINE.matcher(line);
                if (!grantLine.find()) {
                    continue;
                }
                // Routine-level EXECUTE grants target the app account so it can call the
                // backfill procedure; they are not privileges on the read-only account and
                // must not be evaluated by the SELECT-only table grant assertions.
                if (ROUTINE_GRANT_LINE.matcher(line).find()) {
                    continue;
                }
                String privilege = grantLine.group(1).trim().toUpperCase(Locale.ROOT);
                assertEquals("SELECT", privilege,
                        "只读授权脚本只允许 SELECT 权限: " + script + " -> " + line.trim());
                Matcher on = GRANT_TARGET.matcher(line);
                assertTrue(on.find(), "无法解析 GRANT 目标: " + line);
                String table = tableTarget(on.group(1));
                assertFalse("*".equals(table), "禁止全库/全表通配授权: " + line);
                for (String forbidden : forbiddenPrivileges) {
                    assertFalse(privilege.contains(forbidden),
                            "GRANT 行含禁止权限 " + forbidden + ": " + line);
                }
            }
        }
    }

    @Test
    void grantScriptsAreIdempotent() throws IOException {
        for (Path script : GRANT_SCRIPTS) {
            String sql = read(script);
            assertTrue(CREATE_USER_IF_NOT_EXISTS.matcher(sql).find(),
                    "用户创建必须使用 CREATE USER IF NOT EXISTS 幂等写法: " + script);
        }
    }

    @Test
    void provisionScriptUsesPasswordPlaceholderOnly() throws IOException {
        String provision = read(GRANT_SCRIPTS.get(1));
        Matcher m = IDENTIFIED_BY.matcher(provision);
        assertTrue(m.find(), "provision 脚本缺少 IDENTIFIED BY 占位密码");
        assertEquals("<REPLACE_WITH_READONLY_PASSWORD>", m.group(1),
                "手动 provision 脚本必须使用占位密码，不得硬编码专用密码");
        // The documented bootstrap default lives only in the init script, never leaked into the
        // manual provision flow.
        assertFalse(provision.contains("AgentReadOnly#2026!"),
                "provision 脚本不得携带 init 引导默认密码");
    }

    @Test
    void composeInitMountPointsAtExistingScriptDirectory() throws IOException {
        String compose = Files.readString(repoRoot().resolve("docker-compose.yml"), StandardCharsets.UTF_8);
        List<String> hostPaths = new ArrayList<>();
        for (String line : compose.split("\\r?\\n")) {
            Matcher m = COMPOSE_MOUNT.matcher(line);
            if (m.find()) {
                hostPaths.add(m.group(1));
            }
        }
        assertFalse(hostPaths.isEmpty(), "docker-compose.yml 未挂载 /docker-entrypoint-initdb.d 初始化目录");

        for (String hostPath : hostPaths) {
            Path dir = repoRoot().resolve(hostPath.substring(2)); // strip "./"
            assertTrue(Files.isDirectory(dir), "compose 挂载的初始化目录不存在: " + hostPath);
            List<Path> sqlFiles = Files.list(dir)
                    .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".sql"))
                    .sorted().toList();
            assertFalse(sqlFiles.isEmpty(), "初始化目录下没有 .sql 脚本: " + hostPath);
            for (Path sql : sqlFiles) {
                assertTrue(Files.isRegularFile(sql), "初始化脚本缺失: " + sql);
                assertTrue(parseGrantedTables(Files.readString(sql, StandardCharsets.UTF_8)).contains("demo_city"),
                        "初始化脚本未包含白名单表授权: " + sql);
            }
        }
    }

    @Test
    void grantedTableNamesArePlainLowercaseIdentifiers() throws IOException {
        for (Path script : GRANT_SCRIPTS) {
            for (String table : parseGrantedTables(read(script))) {
                assertNotNull(table);
                assertFalse(table.contains("`"), "授权表名不应残留反引号: " + table);
                assertFalse(table.contains("."), "授权表名不应残留 schema 前缀: " + table);
                assertEquals(table, table.toLowerCase(Locale.ROOT), "授权表名必须小写: " + table);
            }
        }
    }
}
