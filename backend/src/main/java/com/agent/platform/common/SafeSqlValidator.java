package com.agent.platform.common;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Strict SQL security guardrail for Controlled Read-Only Text-to-SQL:
 *   1. Allows ONLY a single SELECT statement (no stacked queries, no comments)
 *   2. Blocks all DDL/DML/DCL/side-effect functions (INSERT, UPDATE, DELETE, DROP, SLEEP, INTO OUTFILE, etc.)
 *   3. Enforces table allowlist (never exposes sys_user or ai_model_provider secrets)
 *   4. Automatically enforces a safe LIMIT cap (max 50 rows)
 */
public final class SafeSqlValidator {

    public static final Set<String> ALLOWED_TABLES = Set.of(
            "ai_session", "ai_message", "ai_knowledge_base", "ai_document",
            "ai_tool_log", "ai_agent", "ai_eval_run", "demo_city"
    );

    private static final Pattern FORBIDDEN_KEYWORDS = Pattern.compile(
            "\\b(INSERT|UPDATE|DELETE|DROP|ALTER|TRUNCATE|CREATE|REPLACE|GRANT|REVOKE|CALL|EXEC|EXECUTE|"
                    + "LOAD_FILE|OUTFILE|DUMPFILE|SLEEP|BENCHMARK|INFORMATION_SCHEMA|PERFORMANCE_SCHEMA|MYSQL|SYS_USER|AI_MODEL_PROVIDER)\\b",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern TABLE_REF_PATTERN = Pattern.compile(
            "\\b(?:FROM|JOIN)\\s+`?([a-zA-Z0-9_]+)`?",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern LIMIT_PATTERN = Pattern.compile("\\bLIMIT\\s+(\\d+)", Pattern.CASE_INSENSITIVE);

    private SafeSqlValidator() {
    }

    public static String validateAndNormalize(String rawSql) {
        if (rawSql == null || rawSql.isBlank()) {
            throw new IllegalArgumentException("SQL 语句不能为空");
        }
        String sql = rawSql.trim();
        // Strip single trailing semicolon
        if (sql.endsWith(";")) {
            sql = sql.substring(0, sql.length() - 1).trim();
        }
        if (sql.contains(";")) {
            throw new IllegalArgumentException("禁止执行多条 SQL 语句（检测到多余分号）");
        }
        if (sql.contains("--") || sql.contains("/*") || sql.contains("*/") || sql.contains("#")) {
            throw new IllegalArgumentException("禁止在 SQL 中使用注释符号");
        }
        String upper = sql.toUpperCase(Locale.ROOT);
        if (!upper.startsWith("SELECT ")) {
            throw new IllegalArgumentException("仅允许执行只读 SELECT 查询语句");
        }
        Matcher forbidden = FORBIDDEN_KEYWORDS.matcher(sql);
        if (forbidden.find()) {
            throw new IllegalArgumentException("检测到禁止的关键字或敏感表: " + forbidden.group(1));
        }

        // Verify all referenced tables belong to the strict allowlist
        Matcher tableMatcher = TABLE_REF_PATTERN.matcher(sql);
        int tableCount = 0;
        while (tableMatcher.find()) {
            tableCount++;
            String table = tableMatcher.group(1).toLowerCase(Locale.ROOT);
            if (!ALLOWED_TABLES.contains(table)) {
                throw new IllegalArgumentException("表 `" + table + "` 不在允许的只读分析白名单内: " + ALLOWED_TABLES);
            }
        }
        if (tableCount == 0) {
            throw new IllegalArgumentException("SELECT 查询必须指定白名单中的分析表");
        }

        // Enforce row limit <= 50
        Matcher lm = LIMIT_PATTERN.matcher(sql);
        if (lm.find()) {
            int limit = Integer.parseInt(lm.group(1));
            if (limit > 50) {
                sql = lm.replaceFirst("LIMIT 50");
            }
        } else {
            sql = sql + " LIMIT 50";
        }
        return sql;
    }
}
