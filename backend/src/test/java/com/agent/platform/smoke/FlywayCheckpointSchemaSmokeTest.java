package com.agent.platform.smoke;

import com.agent.platform.entity.AiAgentCheckpoint;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Flyway migration static smoke test for the {@code ai_agent_checkpoint} table (no database).
 *
 * <p>Focus (complementary to {@code schema.MigrationVersionOrderTest} and
 * {@code schema.SchemaConsistencyGuardTest}, which cover version order and the full entity/DDL
 * matrix):</p>
 * <ul>
 *   <li>V1..V5 migration files exist, versions unique and contiguous;</li>
 *   <li>checkpoint table columns, unique/secondary indexes and timestamp columns match the DDL;</li>
 *   <li>every {@link AiAgentCheckpoint} persisted field maps to a column that exists in the DDL;</li>
 *   <li>each migration file splits into parseable statements without DB access.</li>
 * </ul>
 */
class FlywayCheckpointSchemaSmokeTest {

    private static final Pattern FILE_NAME = Pattern.compile("^V(\\d+)__[^/]+\\.sql$");
    private static final Pattern CREATE_TABLE = Pattern.compile(
            "CREATE\\s+TABLE\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?(?:`([^`]+)`|([A-Za-z_][A-Za-z0-9_]*))\\s*\\(",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern COLUMN_DECL = Pattern.compile(
            "^\\s*`?([A-Za-z_][A-Za-z0-9_]*)`?\\s+", Pattern.CASE_INSENSITIVE);
    private static final Pattern INDEX_DECL = Pattern.compile(
            "(?:UNIQUE\\s+)?(?:KEY|INDEX)\\s+(?:`([^`]+)`|([A-Za-z_][A-Za-z0-9_]*))",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern IDENTIFIER = Pattern.compile("`([^`]+)`|([A-Za-z_][A-Za-z0-9_]*)");

    private static Path migrationDir;
    private static Map<String, String> migrationSql;

    private static Path locateModuleRoot() {
        Path dir = Path.of("").toAbsolutePath();
        while (dir != null) {
            if (Files.isDirectory(dir.resolve("src/main/resources/db/migration"))) {
                return dir;
            }
            dir = dir.getParent();
        }
        return Path.of("backend").toAbsolutePath();
    }

    @org.junit.jupiter.api.BeforeAll
    static void loadMigrations() throws IOException {
        Path root = locateModuleRoot();
        migrationDir = root.resolve("src/main/resources/db/migration");
        migrationSql = new LinkedHashMap<>();
        List<Path> files = Files.list(migrationDir)
                .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".sql"))
                .sorted()
                .toList();
        for (Path file : files) {
            migrationSql.put(file.getFileName().toString(), Files.readString(file, StandardCharsets.UTF_8));
        }
    }

    @Test
    void flywayVersionsOneToFiveAreUniqueAndPresent() {
        Set<Long> versions = new HashSet<>();
        for (String name : migrationSql.keySet()) {
            Matcher m = FILE_NAME.matcher(name);
            assertTrue(m.matches(), "invalid Flyway filename: " + name);
            versions.add(Long.parseLong(m.group(1)));
        }
        assertEquals(migrationSql.size(), versions.size(), "duplicate Flyway versions present");
        for (long v = 1; v <= 5; v++) {
            assertTrue(versions.contains(v), "missing migration version V" + v);
        }
    }

    @Test
    void everyMigrationSplitsIntoParseableStatements() {
        for (Map.Entry<String, String> e : migrationSql.entrySet()) {
            List<String> statements = splitStatements(e.getValue());
            assertTrue(!statements.isEmpty() || e.getValue().isBlank(),
                    "migration " + e.getKey() + " produced no statements");
        }
    }

    @Test
    void checkpointTableColumnsAndIndexesMatchDdl() {
        String sql = checkpointMigrationSql();
        TableBody body = extractTableBody(sql, "ai_agent_checkpoint");
        assertNotNull(body, "ai_agent_checkpoint table must be declared in V5");

        Set<String> expectedColumns = Set.of(
                "id", "checkpoint_key", "user_id", "session_id", "approval_id", "tool_name",
                "params_json", "state", "result_text", "decision_note", "last_error",
                "created_at", "updated_at", "expire_at");
        assertEquals(expectedColumns, body.columns(),
                "checkpoint DDL column set drifted from the expected schema");

        // Timestamp columns must exist with a DATETIME type.
        for (String ts : List.of("created_at", "updated_at", "expire_at")) {
            assertTrue(body.columnDeclarations().getOrDefault(ts, "").toUpperCase(Locale.ROOT).contains("DATETIME"),
                    "timestamp column " + ts + " must be DATETIME");
        }

        assertEquals(List.of("approval_id"), body.indexes().get("uk_chk_approval"),
                "unique approval index columns drifted");
        assertEquals(List.of("user_id", "state", "id"), body.indexes().get("idx_chk_user_state"),
                "user/state index columns drifted");
        assertEquals(List.of("expire_at"), body.indexes().get("idx_chk_expire"),
                "expiry index columns drifted");
    }

    @Test
    void everyEntityFieldMapsToAnExistingCheckpointColumn() throws Exception {
        String sql = checkpointMigrationSql();
        TableBody body = extractTableBody(sql, "ai_agent_checkpoint");
        assertNotNull(body);

        Map<String, String> entityToColumn = new LinkedHashMap<>();
        for (Field field : AiAgentCheckpoint.class.getDeclaredFields()) {
            if (java.lang.reflect.Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) {
                continue;
            }
            entityToColumn.put(field.getName(), camelToUnderscore(field.getName()));
        }
        List<String> unmapped = new ArrayList<>();
        for (Map.Entry<String, String> e : entityToColumn.entrySet()) {
            if (!body.columns().contains(e.getValue())) {
                unmapped.add(e.getKey() + " -> " + e.getValue());
            }
        }
        assertTrue(unmapped.isEmpty(), "entity fields without a DDL column: " + unmapped);
    }

    private String checkpointMigrationSql() {
        return migrationSql.entrySet().stream()
                .filter(e -> e.getKey().startsWith("V5__"))
                .map(Map.Entry::getValue)
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("V5 checkpoint migration missing"));
    }

    private record TableBody(Set<String> columns,
                             Map<String, String> columnDeclarations,
                             Map<String, List<String>> indexes) {
    }

    private static TableBody extractTableBody(String sql, String tableName) {
        Matcher cm = CREATE_TABLE.matcher(sql);
        if (!cm.find()) {
            return null;
        }
        String table = (cm.group(1) != null ? cm.group(1) : cm.group(2)).toLowerCase(Locale.ROOT);
        if (!table.equals(tableName)) {
            return null;
        }
        int open = sql.indexOf('(', cm.start());
        int close = matchingParen(sql, open);
        String body = sql.substring(open + 1, close);

        Set<String> columns = new HashSet<>();
        Map<String, String> declarations = new LinkedHashMap<>();
        Map<String, List<String>> indexes = new LinkedHashMap<>();
        for (String part : splitTopLevel(body)) {
            String p = part.trim();
            if (p.isEmpty()) {
                continue;
            }
            String upper = p.toUpperCase(Locale.ROOT);
            if (upper.startsWith("PRIMARY KEY") || upper.startsWith("UNIQUE KEY")
                    || upper.startsWith("KEY ") || upper.startsWith("INDEX ") || upper.startsWith("UNIQUE ")) {
                Matcher im = INDEX_DECL.matcher(p);
                if (im.find()) {
                    String idxName = (im.group(1) != null ? im.group(1) : im.group(2)).toLowerCase(Locale.ROOT);
                    indexes.put(idxName, parseIndexColumns(p));
                }
            } else {
                Matcher col = COLUMN_DECL.matcher(p);
                if (col.find()) {
                    String colName = col.group(1).toLowerCase(Locale.ROOT);
                    columns.add(colName);
                    declarations.put(colName, p);
                }
            }
        }
        return new TableBody(columns, declarations, indexes);
    }

    private static List<String> parseIndexColumns(String part) {
        int o = part.indexOf('(');
        int c = part.lastIndexOf(')');
        List<String> cols = new ArrayList<>();
        if (o < 0 || c <= o) {
            return cols;
        }
        for (String token : part.substring(o + 1, c).split(",")) {
            Matcher m = IDENTIFIER.matcher(token.trim());
            if (m.find()) {
                cols.add((m.group(1) != null ? m.group(1) : m.group(2)).toLowerCase(Locale.ROOT));
            }
        }
        return cols;
    }

    private static int matchingParen(String stmt, int open) {
        int depth = 0;
        for (int i = open; i < stmt.length(); i++) {
            char c = stmt.charAt(i);
            if (c == '(') depth++;
            if (c == ')') {
                depth--;
                if (depth == 0) return i;
            }
        }
        return stmt.length() - 1;
    }

    private static List<String> splitTopLevel(String body) {
        List<String> parts = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        int depth = 0;
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (c == '(') depth++;
            if (c == ')') depth--;
            if (c == ',' && depth == 0) {
                parts.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        parts.add(cur.toString());
        return parts;
    }

    static List<String> splitStatements(String sql) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inString = false;
        boolean escape = false;
        boolean inLineComment = false;
        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (inLineComment) {
                if (c == '\n') inLineComment = false;
                continue;
            }
            if (inString) {
                if (escape) { escape = false; }
                else if (c == '\\') { escape = true; }
                else if (c == '\'') {
                    if (i + 1 < sql.length() && sql.charAt(i + 1) == '\'') { i++; continue; }
                    inString = false;
                }
                cur.append(c);
                continue;
            }
            if (c == '-' && i + 1 < sql.length() && sql.charAt(i + 1) == '-') {
                inLineComment = true;
                i++;
                continue;
            }
            if (c == '\'') inString = true;
            if (c == ';') {
                if (!cur.toString().trim().isEmpty()) out.add(cur.toString().trim());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        if (!cur.toString().trim().isEmpty()) out.add(cur.toString().trim());
        return out;
    }

    private static String camelToUnderscore(String name) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (Character.isUpperCase(c)) {
                if (i > 0) sb.append('_');
                sb.append(Character.toLowerCase(c));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}
