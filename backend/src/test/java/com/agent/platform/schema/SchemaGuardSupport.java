package com.agent.platform.schema;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.io.IOException;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 纯静态分析工具：读取 Flyway 迁移 SQL、反射扫描 MyBatis-Plus 实体类，不连接任何真实数据库。
 * 供 {@link SchemaConsistencyGuardTest} 与 {@link MigrationVersionOrderTest} 复用。
 */
final class SchemaGuardSupport {

    private SchemaGuardSupport() {
    }

    // ------------------------------------------------------------------
    // 数据模型
    // ------------------------------------------------------------------

    /** DDL 列定义。 */
    record ColumnDef(String name, boolean notNullNoDefault, boolean autoIncrement) {
    }

    /** 索引引用（KEY / INDEX / UNIQUE KEY / CREATE INDEX）。 */
    record IndexRef(String name, List<String> columns) {
    }

    /** 单张表合并迁移后的最终结构。 */
    static final class TableSchema {
        final String name;
        final Map<String, ColumnDef> columns = new LinkedHashMap<>();
        final List<IndexRef> indexes = new ArrayList<>();

        TableSchema(String name) {
            this.name = name;
        }

        String name() {
            return name;
        }

        Map<String, ColumnDef> columns() {
            return columns;
        }

        List<IndexRef> indexes() {
            return indexes;
        }
    }

    /** 实体类映射结果：实体持久化字段 -> 下划线列名。 */
    record EntityMapping(String simpleClassName, String tableName, Map<String, String> fieldToColumn) {
    }

    // ------------------------------------------------------------------
    // 路径定位
    // ------------------------------------------------------------------

    /** 从当前工作目录向上查找包含 src/main/resources/db/migration 的模块根目录。 */
    static Path locateModuleRoot() {
        Path dir = Path.of("").toAbsolutePath();
        while (dir != null) {
            if (Files.isDirectory(dir.resolve("src/main/resources/db/migration"))) {
                return dir;
            }
            dir = dir.getParent();
        }
        // 兜底：surefire 默认以 backend/ 为 basedir
        return Path.of("backend").toAbsolutePath();
    }

    static Path migrationDir(Path root) {
        return root.resolve("src/main/resources/db/migration");
    }

    static Path entityDir(Path root) {
        return root.resolve("src/main/java/com/agent/platform/entity");
    }

    static Path mapperDir(Path root) {
        return root.resolve("src/main/java/com/agent/platform/mapper");
    }

    static Path applicationYml(Path root) {
        return root.resolve("src/main/resources/application.yml");
    }

    // ------------------------------------------------------------------
    // DDL 解析
    // ------------------------------------------------------------------

    private static final Pattern CREATE_TABLE = Pattern.compile(
            "CREATE\\s+TABLE\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?(?:`([^`]+)`|([A-Za-z_][A-Za-z0-9_]*))\\s*\\(",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern ALTER_TABLE = Pattern.compile(
            "ALTER\\s+TABLE\\s+(?:`([^`]+)`|([A-Za-z_][A-Za-z0-9_]*))",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern CREATE_INDEX = Pattern.compile(
            "CREATE\\s+(?:UNIQUE\\s+)?INDEX\\s+\\S+\\s+ON\\s+(?:`([^`]+)`|([A-Za-z_][A-Za-z0-9_]*))\\s*\\((.*?)\\)",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern ADD_COLUMN = Pattern.compile(
            "ADD\\s+(?:COLUMN\\s+)?(?:`([^`]+)`|([A-Za-z_][A-Za-z0-9_]*))",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern INDEX_NAME = Pattern.compile(
            "(?:UNIQUE\\s+)?(?:KEY|INDEX)\\s+(?:`([^`]+)`|([A-Za-z_][A-Za-z0-9_]*))",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern IDENTIFIER = Pattern.compile(
            "`([^`]+)`|([A-Za-z_][A-Za-z0-9_]*)");

    /** 按文件名顺序（Flyway 应用顺序）解析全部迁移脚本，合并出每张表的最终结构。 */
    static Map<String, TableSchema> parseAllMigrations(Path migrationDir) throws IOException {
        Map<String, TableSchema> schemas = new LinkedHashMap<>();
        List<Path> files = Files.list(migrationDir)
                .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".sql"))
                .sorted()
                .toList();
        for (Path file : files) {
            parseMigrationFile(file, schemas);
        }
        return schemas;
    }

    private static void parseMigrationFile(Path file, Map<String, TableSchema> schemas) throws IOException {
        String sql = Files.readString(file, StandardCharsets.UTF_8);
        for (String stmt : splitStatements(sql)) {
            String s = stmt.replaceAll("\\s+", " ").trim();
            if (s.isEmpty()) {
                continue;
            }
            String upper = s.toUpperCase(Locale.ROOT);
            if (upper.startsWith("CREATE TABLE")) {
                parseCreateTable(s, schemas);
            } else if (upper.startsWith("ALTER TABLE")) {
                parseAlterTable(s, schemas);
            } else if (upper.startsWith("CREATE INDEX") || upper.startsWith("CREATE UNIQUE INDEX")) {
                parseCreateIndex(s, schemas);
            }
        }
    }

    /** 按语句末尾分号切分，字符串字面量与注释内的分号不参与切分。 */
    static List<String> splitStatements(String sql) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        int i = 0;
        int n = sql.length();
        boolean inLineComment = false;
        boolean inBlockComment = false;
        boolean inString = false;
        boolean escape = false;
        while (i < n) {
            char c = sql.charAt(i);
            if (inLineComment) {
                if (c == '\n') {
                    inLineComment = false;
                    cur.append(c);
                }
                i++;
                continue;
            }
            if (inBlockComment) {
                if (c == '*' && i + 1 < n && sql.charAt(i + 1) == '/') {
                    inBlockComment = false;
                    i += 2;
                } else {
                    i++;
                }
                continue;
            }
            if (inString) {
                if (escape) {
                    escape = false;
                    cur.append(c);
                    i++;
                    continue;
                }
                if (c == '\\') {
                    escape = true;
                    cur.append(c);
                    i++;
                    continue;
                }
                if (c == '\'') {
                    if (i + 1 < n && sql.charAt(i + 1) == '\'') {
                        cur.append("''");
                        i += 2;
                        continue;
                    }
                    inString = false;
                }
                cur.append(c);
                i++;
                continue;
            }
            if (c == '-' && i + 1 < n && sql.charAt(i + 1) == '-') {
                inLineComment = true;
                i += 2;
                continue;
            }
            if (c == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
                inBlockComment = true;
                i += 2;
                continue;
            }
            if (c == '\'') {
                inString = true;
                cur.append(c);
                i++;
                continue;
            }
            if (c == ';') {
                out.add(cur.toString().trim());
                cur.setLength(0);
                i++;
                continue;
            }
            cur.append(c);
            i++;
        }
        if (!cur.toString().trim().isEmpty()) {
            out.add(cur.toString().trim());
        }
        return out;
    }

    private static void parseCreateTable(String stmt, Map<String, TableSchema> schemas) {
        Matcher m = CREATE_TABLE.matcher(stmt);
        if (!m.find()) {
            return;
        }
        String table = (m.group(1) != null ? m.group(1) : m.group(2)).toLowerCase(Locale.ROOT);
        int open = stmt.indexOf('(', m.start());
        int close = matchingParen(stmt, open);
        String body = stmt.substring(open + 1, close);
        TableSchema ts = new TableSchema(table);
        for (String part : splitTopLevel(body)) {
            String p = part.trim();
            if (p.isEmpty()) {
                continue;
            }
            String pu = p.toUpperCase(Locale.ROOT);
            if (pu.startsWith("PRIMARY KEY") || pu.startsWith("UNIQUE KEY") || pu.startsWith("UNIQUE INDEX")
                    || pu.startsWith("KEY ") || pu.startsWith("INDEX ") || pu.startsWith("CONSTRAINT")
                    || pu.startsWith("FOREIGN KEY") || pu.startsWith("UNIQUE ")) {
                ts.indexes.add(new IndexRef(extractIndexName(p), parseIndexColumns(p)));
            } else {
                String colName = firstIdentifier(p);
                boolean notNull = p.matches(".*\\bNOT\\s+NULL\\b.*");
                boolean hasDefault = p.matches(".*\\bDEFAULT\\b.*");
                boolean autoInc = p.matches(".*\\bAUTO_INCREMENT\\b.*");
                ts.columns.put(colName, new ColumnDef(colName, notNull && !hasDefault, autoInc));
            }
        }
        schemas.put(ts.name, ts);
    }

    private static void parseAlterTable(String stmt, Map<String, TableSchema> schemas) {
        Matcher m = ALTER_TABLE.matcher(stmt);
        if (!m.find()) {
            return;
        }
        String table = (m.group(1) != null ? m.group(1) : m.group(2)).toLowerCase(Locale.ROOT);
        TableSchema ts = schemas.get(table);
        String upperBody = stmt.toUpperCase(Locale.ROOT);
        // ADD [UNIQUE] KEY / INDEX (...)
        if (upperBody.matches(".*ADD\\s+(?:UNIQUE\\s+)?(?:INDEX|KEY).*")) {
            if (ts != null) {
                ts.indexes.add(new IndexRef(extractIndexName(stmt), parseIndexColumns(stmt)));
            }
            return;
        }
        // ADD [COLUMN] col_name ...
        Matcher am = ADD_COLUMN.matcher(stmt);
        if (am.find() && ts != null) {
            String col = (am.group(1) != null ? am.group(1) : am.group(2)).toLowerCase(Locale.ROOT);
            boolean notNull = stmt.matches(".*\\bNOT\\s+NULL\\b.*");
            boolean hasDefault = stmt.matches(".*\\bDEFAULT\\b.*");
            boolean autoInc = stmt.matches(".*\\bAUTO_INCREMENT\\b.*");
            ts.columns.put(col, new ColumnDef(col, notNull && !hasDefault, autoInc));
        }
    }

    private static void parseCreateIndex(String stmt, Map<String, TableSchema> schemas) {
        Matcher m = CREATE_INDEX.matcher(stmt);
        if (!m.find()) {
            return;
        }
        String table = (m.group(1) != null ? m.group(1) : m.group(2)).toLowerCase(Locale.ROOT);
        TableSchema ts = schemas.get(table);
        if (ts != null) {
            String indexName = extractIndexName(stmt);
            ts.indexes.add(new IndexRef(indexName, parseIndexColumns(m.group(3))));
        }
    }

    private static int matchingParen(String stmt, int open) {
        int depth = 0;
        for (int i = open; i < stmt.length(); i++) {
            char c = stmt.charAt(i);
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return stmt.length() - 1;
    }

    /** 按顶层逗号切分（括号内逗号不切分）。 */
    private static List<String> splitTopLevel(String body) {
        List<String> parts = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        int depth = 0;
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
            }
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

    private static String firstIdentifier(String part) {
        Matcher m = IDENTIFIER.matcher(part);
        m.find();
        return (m.group(1) != null ? m.group(1) : m.group(2)).toLowerCase(Locale.ROOT);
    }

    private static List<String> parseIndexColumns(String part) {
        int o = part.indexOf('(');
        int c = part.lastIndexOf(')');
        List<String> cols = new ArrayList<>();
        if (o < 0 || c < 0 || c <= o) {
            return cols;
        }
        String inner = part.substring(o + 1, c);
        for (String token : inner.split(",")) {
            Matcher m = IDENTIFIER.matcher(token.trim());
            if (m.find()) {
                cols.add((m.group(1) != null ? m.group(1) : m.group(2)).toLowerCase(Locale.ROOT));
            }
        }
        return cols;
    }

    private static String extractIndexName(String part) {
        Matcher m = INDEX_NAME.matcher(part);
        if (m.find()) {
            return (m.group(1) != null ? m.group(1) : m.group(2)).toLowerCase(Locale.ROOT);
        }
        return "";
    }

    // ------------------------------------------------------------------
    // 实体反射扫描
    // ------------------------------------------------------------------

    static List<EntityMapping> scanEntities(Path entityDir) throws IOException, ClassNotFoundException {
        List<EntityMapping> result = new ArrayList<>();
        List<Path> files = Files.list(entityDir)
                .filter(p -> p.getFileName().toString().endsWith(".java"))
                .sorted()
                .toList();
        for (Path file : files) {
            String src = Files.readString(file, StandardCharsets.UTF_8);
            Matcher pm = Pattern.compile("package\\s+([\\w.]+)").matcher(src);
            String pkg = pm.find() ? pm.group(1) : "";
            String simple = file.getFileName().toString().replaceAll("\\.java$", "");
            Class<?> cls = Class.forName(pkg + "." + simple, false,
                    SchemaGuardSupport.class.getClassLoader());
            TableName tn = cls.getAnnotation(TableName.class);
            if (tn == null) {
                continue;
            }
            String table = tn.value().toLowerCase(Locale.ROOT);
            Map<String, String> fieldToColumn = new LinkedHashMap<>();
            for (Field field : cls.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) {
                    continue;
                }
                TableField tf = field.getAnnotation(TableField.class);
                if (tf != null && !tf.exist()) {
                    continue;
                }
                String col = null;
                if (tf != null && !tf.value().isEmpty()) {
                    col = tf.value();
                } else {
                    TableId tid = field.getAnnotation(TableId.class);
                    if (tid != null && !tid.value().isEmpty()) {
                        col = tid.value();
                    }
                }
                if (col == null) {
                    col = camelToUnderscore(field.getName());
                }
                fieldToColumn.put(field.getName(), col.toLowerCase(Locale.ROOT));
            }
            result.add(new EntityMapping(simple, table, fieldToColumn));
        }
        return result;
    }

    /** 与 MyBatis-Plus mapUnderscoreToCamelCase 互逆的驼峰转下划线规则。 */
    static String camelToUnderscore(String name) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (Character.isUpperCase(c)) {
                if (i > 0) {
                    sb.append('_');
                }
                sb.append(Character.toLowerCase(c));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // 配置与 Mapper SQL 扫描
    // ------------------------------------------------------------------

    static boolean isUnderscoreCamelCaseEnabled(Path applicationYml) throws IOException {
        String yml = Files.readString(applicationYml, StandardCharsets.UTF_8);
        return yml.matches("(?s).*map-underscore-to-camel-case\\s*:\\s*true.*");
    }

    private static final List<String> SQL_ANNOTATIONS =
            List.of("Select", "Update", "Insert", "Delete");

    private static final Pattern SQL_TABLE = Pattern.compile(
            "\\b(?:FROM|JOIN|INTO|UPDATE)\\s+`?([A-Za-z_][A-Za-z0-9_]*)`?",
            Pattern.CASE_INSENSITIVE);

    /** 扫描 Mapper 接口注解 SQL（@Select/@Update/@Insert/@Delete）中出现的表名。 */
    static List<String> mapperReferencedTables(Path mapperDir) throws IOException, ClassNotFoundException {
        List<String> tables = new ArrayList<>();
        List<Path> files = Files.list(mapperDir)
                .filter(p -> p.getFileName().toString().endsWith(".java"))
                .sorted()
                .toList();
        for (Path file : files) {
            String src = Files.readString(file, StandardCharsets.UTF_8);
            Matcher pm = Pattern.compile("package\\s+([\\w.]+)").matcher(src);
            String pkg = pm.find() ? pm.group(1) : "";
            String simple = file.getFileName().toString().replaceAll("\\.java$", "");
            Class<?> cls = Class.forName(pkg + "." + simple, false,
                    SchemaGuardSupport.class.getClassLoader());
            for (var method : cls.getDeclaredMethods()) {
                collectSqlTables(method, tables);
            }
            for (var field : cls.getDeclaredFields()) {
                collectSqlTables(field, tables);
            }
        }
        return tables;
    }

    private static void collectSqlTables(AnnotatedElement element, List<String> tables) {
        for (var annotation : element.getDeclaredAnnotations()) {
            String name = annotation.annotationType().getSimpleName();
            if (!SQL_ANNOTATIONS.contains(name)) {
                continue;
            }
            try {
                Object value = annotation.annotationType().getMethod("value").invoke(annotation);
                if (value instanceof String[] sqls) {
                    for (String sql : sqls) {
                        Matcher m = SQL_TABLE.matcher(sql);
                        while (m.find()) {
                            tables.add(m.group(1).toLowerCase(Locale.ROOT));
                        }
                    }
                }
            } catch (ReflectiveOperationException ignored) {
                // 注解 value() 不可读时跳过，不影响其余检查
            }
        }
    }
}
