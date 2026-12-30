package com.agent.platform.common;

import net.sf.jsqlparser.JSQLParserException;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.Function;
import net.sf.jsqlparser.expression.LongValue;
import net.sf.jsqlparser.expression.operators.conditional.AndExpression;
import net.sf.jsqlparser.expression.operators.relational.EqualsTo;
import net.sf.jsqlparser.expression.operators.relational.ParenthesedExpressionList;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.Statements;
import net.sf.jsqlparser.statement.select.Limit;
import net.sf.jsqlparser.statement.select.Offset;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.Select;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * AST-level SQL security & multi-tenant row-level isolation guardrail backed by JSqlParser 5.2:
 *   1. Rejects comments, stacked statements, and any non-SELECT AST (blocks all DDL/DML/DCL)
 *   2. Rejects locking reads (FOR UPDATE / SHARE) and SELECT INTO OUTFILE/table
 *   3. Walks the full AST with lexical CTE scoping (subqueries, UNIONs, WITH CTEs) to:
 *        - Block dangerous/side-effect functions (SLEEP, BENCHMARK, LOAD_FILE, GET_LOCK, etc.)
 *        - Block cross-schema / system-schema access (e.g. mysql.user, information_schema.*)
 *        - Enforce strict allowlist across all physical tables (forward CTE aliases and non-recursive
 *          self-references inside a CTE body are treated as physical tables, not CTE references)
 *   4. Automatically rewrites every PlainSelect touching tenant-scoped physical tables to inject
 *      `(existing_where) AND <qualifier>.user_id = <tenantUserId>` (Parenthesis-wrapped to defeat OR 1=1 escapes)
 *   5. Enforces hard row cap (LIMIT <= 50) and safe offset cap (OFFSET <= 1000) directly on the AST
 */
public final class SafeSqlValidator {

    public static final int MAX_ROWS = 50;
    public static final long MAX_OFFSET = 1000L;

    public static final Set<String> TENANT_SCOPED_TABLES = Set.of(
            "ai_session", "ai_message", "ai_knowledge_base", "ai_document",
            "ai_tool_log", "ai_agent", "ai_eval_run"
    );

    public static final Set<String> ALLOWED_TABLES = Set.of(
            "ai_session", "ai_message", "ai_knowledge_base", "ai_document",
            "ai_tool_log", "ai_agent", "ai_eval_run", "demo_city"
    );

    private static final Set<String> FORBIDDEN_FUNCTIONS = Set.of(
            "sleep", "benchmark", "load_file", "get_lock", "release_lock",
            "release_all_locks", "is_free_lock", "is_used_lock",
            "updatexml", "extractvalue", "sys_exec", "sys_eval", "inet_aton"
    );

    private SafeSqlValidator() {
    }

    /**
     * Validates and normalizes a read-only SQL statement without tenant rewriting
     * (suitable for non-tenant tables such as {@code demo_city} or structural unit tests).
     */
    public static String validateAndNormalize(String rawSql) {
        return validateAndNormalize(rawSql, null, false);
    }

    /**
     * Validates and rewrites tenant-scoped tables with `user_id = tenantUserId`.
     * Fails closed if any tenant-scoped table is queried when {@code tenantUserId} is null.
     */
    public static String validateForTenant(String rawSql, Long tenantUserId) {
        return validateAndNormalize(rawSql, tenantUserId, true);
    }

    /**
     * Validates, enforces AST-level multi-tenant row isolation (`user_id = tenantUserId`) on all
     * tenant-scoped tables, and caps LIMIT/OFFSET on the AST.
     */
    public static String validateAndNormalize(String rawSql, Long tenantUserId) {
        return validateAndNormalize(rawSql, tenantUserId, false);
    }

    private static String validateAndNormalize(String rawSql, Long tenantUserId, boolean requireTenantForScopedTables) {
        if (rawSql == null || rawSql.isBlank()) {
            throw new IllegalArgumentException("SQL 语句不能为空");
        }
        String sql = rawSql.trim();
        String masked = maskQuotedSections(sql);
        // Allow at most one trailing terminator semicolon outside quoted literals/identifiers.
        if (sql.endsWith(";") && masked.charAt(masked.length() - 1) == ';') {
            sql = sql.substring(0, sql.length() - 1).trim();
            masked = maskQuotedSections(sql);
        }
        if (masked.contains(";")) {
            throw new IllegalArgumentException("禁止执行多条 SQL 语句（检测到多余分号）");
        }
        if (masked.contains("--") || masked.contains("/*") || masked.contains("*/") || masked.contains("#")) {
            throw new IllegalArgumentException("禁止在 SQL 中使用注释符号");
        }
        String upperMasked = masked.toUpperCase(Locale.ROOT);
        if (upperMasked.contains("INTO OUTFILE") || upperMasked.contains("INTO DUMPFILE")) {
            throw new IllegalArgumentException("禁止使用 INTO OUTFILE / DUMPFILE 导出文件");
        }
        // Reject BOM / invisible zero-width characters outside quoted literals (fail closed).
        for (int i = 0; i < masked.length(); i++) {
            char ch = masked.charAt(i);
            if (ch == '\uFEFF' || ch == '\u200B' || ch == '\u200E' || ch == '\u200F') {
                throw new IllegalArgumentException("SQL 包含非法的不可见控制字符，已拒绝执行");
            }
        }
        // Pre-parse nesting depth guard: 2000 nested parentheses can overflow parser stacks (StackOverflowError).
        int depth = 0;
        int maxDepth = 0;
        for (int i = 0; i < masked.length(); i++) {
            char ch = masked.charAt(i);
            if (ch == '(') {
                depth++;
                if (depth > maxDepth) maxDepth = depth;
                if (depth > 100) {
                    throw new IllegalArgumentException("SQL 括号嵌套层级超过安全上限（最大 100 层），已拒绝");
                }
            } else if (ch == ')') {
                if (depth > 0) depth--;
            }
        }

        // 1. Parse full SQL into AST (rejects malformed or stacked statements)
        Statement stmt;
        try {
            Statements parsed = CCJSqlParserUtil.parseStatements(sql);
            if (parsed == null || parsed.size() != 1) {
                throw new IllegalArgumentException("仅允许执行单条只读 SELECT 查询语句");
            }
            stmt = parsed.get(0);
        } catch (IllegalArgumentException iae) {
            throw iae;
        } catch (StackOverflowError soe) {
            throw new IllegalArgumentException("SQL 结构过于复杂导致解析栈溢出风险，已安全拒绝", soe);
        } catch (JSQLParserException e) {
            // Never echo parser token dumps (raw user SQL fragments) back into tool output.
            throw new IllegalArgumentException("SQL 语法解析失败或包含不支持的危险语法", e);
        }

        if (!(stmt instanceof Select select)) {
            throw new IllegalArgumentException("仅允许执行只读 SELECT 查询语句（已拦截非查询语句）");
        }

        // 2. Reject locking reads (FOR UPDATE / FOR SHARE)
        if (select.getForMode() != null || select.getForUpdateTable() != null) {
            throw new IllegalArgumentException("禁止在只读分析查询中使用加锁读（FOR UPDATE / SHARE）");
        }

        // 3-5. Scope-aware AST traversal: verify every PlainSelect, Function, and physical Table;
        // collect PlainSelects and their physical direct FROM/JOIN tables for tenant rewrite.
        AtomicInteger physicalTableCount = new AtomicInteger(0);
        List<PlainSelect> visitedPlainSelects = new ArrayList<>();
        Map<PlainSelect, List<Table>> directPhysicalTables = new IdentityHashMap<>();

        try {
        SqlAstScopeWalker.walk(select, new SqlAstScopeWalker.Listener() {
            @Override
            public void onPlainSelect(PlainSelect ps, Set<String> visibleCtes) {
                if (ps.getIntoTables() != null && !ps.getIntoTables().isEmpty()) {
                    throw new IllegalArgumentException("禁止使用 SELECT INTO 写入或导出数据");
                }
                if (ps.getIntoTempTable() != null) {
                    throw new IllegalArgumentException("禁止使用 SELECT INTO TEMPORARY TABLE 写入数据");
                }
                if (ps.getForMode() != null || ps.getForUpdateTable() != null) {
                    throw new IllegalArgumentException("禁止在只读分析查询中使用加锁读（FOR UPDATE / SHARE）");
                }
                if ((ps.getLateralViews() != null && !ps.getLateralViews().isEmpty())
                        || ps.getPivot() != null || ps.getUnPivot() != null) {
                    throw new IllegalArgumentException("不支持的特殊查询结构已拦截");
                }
                visitedPlainSelects.add(ps);
            }

            @Override
            public void onDirectPhysicalTable(Table table, PlainSelect ps) {
                String schema = table.getSchemaName();
                if (schema != null && !schema.isBlank()) {
                    throw new IllegalArgumentException("禁止跨库或指定 Schema 查询");
                }
                String name = stripQuotes(table.getName()).toLowerCase(Locale.ROOT);
                if (!ALLOWED_TABLES.contains(name)) {
                    throw new IllegalArgumentException("目标表不在允许的只读分析白名单内（已拒绝访问）");
                }
                physicalTableCount.incrementAndGet();
                directPhysicalTables.computeIfAbsent(ps, k -> new ArrayList<>()).add(table);
            }

            @Override
            public void onFunction(Function function) {
                if (function.getName() != null) {
                    String raw = stripQuotes(function.getName());
                    int dot = raw.lastIndexOf('.');
                    String fn = (dot >= 0 ? raw.substring(dot + 1) : raw).toLowerCase(Locale.ROOT);
                    if (FORBIDDEN_FUNCTIONS.contains(fn)) {
                        throw new IllegalArgumentException("检测到禁止的高危函数，已拦截");
                    }
                }
            }
        });

        } catch (StackOverflowError soe) {
            throw new IllegalArgumentException("SQL 结构过于复杂导致遍历栈溢出风险，已安全拒绝", soe);
        }

        if (physicalTableCount.get() == 0) {
            throw new IllegalArgumentException("SELECT 查询必须指定白名单中的分析表");
        }

        // 5. AST-level Multi-Tenant Row Isolation on every physical tenant-scoped table reference
        for (PlainSelect ps : visitedPlainSelects) {
            injectTenantPredicate(ps, directPhysicalTables.getOrDefault(ps, List.of()),
                    tenantUserId, requireTenantForScopedTables);
        }

        // 6. Enforce safe LIMIT (<= 50) and OFFSET (<= 1000) directly on the AST
        enforceAstLimitAndOffset(select);
        for (PlainSelect ps : visitedPlainSelects) {
            enforceAstLimitAndOffset(ps);
        }
        return select.toString();
    }

    private static void injectTenantPredicate(PlainSelect ps, List<Table> directTables,
                                              Long tenantUserId, boolean requireTenantForScopedTables) {
        if (directTables == null || directTables.isEmpty()) {
            return;
        }
        Expression combinedTenantFilter = null;
        for (Table t : directTables) {
            String rawName = stripQuotes(t.getName()).toLowerCase(Locale.ROOT);
            if (!TENANT_SCOPED_TABLES.contains(rawName)) {
                continue;
            }
            if (tenantUserId == null) {
                if (requireTenantForScopedTables) {
                    throw new IllegalArgumentException("访问多租户分析表缺少租户身份上下文");
                }
                continue;
            }
            String qualifier = qualifierOf(t, rawName);
            EqualsTo eq = new EqualsTo(new Column(new Table(qualifier), "user_id"), new LongValue(tenantUserId));
            combinedTenantFilter = (combinedTenantFilter == null) ? eq : new AndExpression(combinedTenantFilter, eq);
        }

        if (combinedTenantFilter == null) {
            return;
        }

        Expression existingWhere = ps.getWhere();
        if (existingWhere == null) {
            ps.setWhere(combinedTenantFilter);
        } else {
            // Wrap original WHERE in parentheses so OR precedence can NEVER escape tenant isolation
            ParenthesedExpressionList<Expression> wrapped = new ParenthesedExpressionList<>(existingWhere);
            ps.setWhere(new AndExpression(wrapped, combinedTenantFilter));
        }
    }

    /** Builds a safe SQL table/alias qualifier preserving alias case and quoting special identifiers. */
    private static String qualifierOf(Table t, String fallbackLowerName) {
        String raw = null;
        if (t.getAlias() != null && t.getAlias().getName() != null && !t.getAlias().getName().isBlank()) {
            raw = t.getAlias().getName().trim();
        } else if (t.getName() != null && !t.getName().isBlank()) {
            raw = stripQuotes(t.getName());
        }
        if (raw == null || raw.isBlank()) {
            return fallbackLowerName;
        }
        if (raw.matches("[A-Za-z0-9_$]+")) {
            return raw;
        }
        String inner = raw.startsWith("`") && raw.endsWith("`") && raw.length() >= 2
                ? raw.substring(1, raw.length() - 1).replace("``", "`")
                : raw;
        return "`" + inner.replace("`", "``") + "`";
    }

    private static void enforceAstLimitAndOffset(Select select) {
        Offset topOffset = select.getOffset();
        if (topOffset != null && topOffset.getOffset() instanceof LongValue lv && lv.getValue() > MAX_OFFSET) {
            throw new IllegalArgumentException("分页偏移量 OFFSET 不允许超过 " + MAX_OFFSET);
        }

        Limit limit = select.getLimit();
        if (limit == null) {
            select.setLimit(new Limit().withRowCount(new LongValue(MAX_ROWS)));
            return;
        }
        if (limit.getOffset() instanceof LongValue ov && ov.getValue() > MAX_OFFSET) {
            throw new IllegalArgumentException("分页偏移量 OFFSET 不允许超过 " + MAX_OFFSET);
        }
        Expression rowCount = limit.getRowCount();
        if (rowCount instanceof LongValue lv) {
            if (lv.getValue() <= 0 || lv.getValue() > MAX_ROWS) {
                limit.setRowCount(new LongValue(MAX_ROWS));
            }
        } else {
            Limit safeLimit = new Limit().withRowCount(new LongValue(MAX_ROWS));
            if (limit.getOffset() instanceof LongValue ov && ov.getValue() >= 0) {
                safeLimit.setOffset(ov);
            }
            select.setLimit(safeLimit);
        }
    }

    private static void enforceAstLimitAndOffset(PlainSelect ps) {
        Offset offset = ps.getOffset();
        if (offset != null && offset.getOffset() instanceof LongValue lv && lv.getValue() > MAX_OFFSET) {
            throw new IllegalArgumentException("分页偏移量 OFFSET 不允许超过 " + MAX_OFFSET);
        }

        Limit limit = ps.getLimit();
        if (limit == null) {
            return;
        }
        if (limit.getOffset() instanceof LongValue ov && ov.getValue() > MAX_OFFSET) {
            throw new IllegalArgumentException("分页偏移量 OFFSET 不允许超过 " + MAX_OFFSET);
        }
        Expression rowCount = limit.getRowCount();
        if (rowCount instanceof LongValue lv) {
            if (lv.getValue() > MAX_ROWS) {
                limit.setRowCount(new LongValue(MAX_ROWS));
            }
        } else {
            Limit safeLimit = new Limit().withRowCount(new LongValue(MAX_ROWS));
            if (limit.getOffset() instanceof LongValue ov && ov.getValue() >= 0) {
                safeLimit.setOffset(ov);
            }
            ps.setLimit(safeLimit);
        }
    }

    private static String maskQuotedSections(String sql) {
        StringBuilder out = new StringBuilder(sql.length());
        char quote = 0;
        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (quote != 0) {
                if (c == '\\' && i + 1 < sql.length()) {
                    out.append("  ");
                    i++;
                    continue;
                }
                if (c == quote) {
                    if (i + 1 < sql.length() && sql.charAt(i + 1) == quote) {
                        out.append("  ");
                        i++;
                        continue;
                    }
                    quote = 0;
                }
                out.append(' ');
            } else {
                if (c == '\'' || c == '"' || c == '`') {
                    quote = c;
                    out.append(' ');
                } else {
                    out.append(c);
                }
            }
        }
        return out.toString();
    }

    private static String stripQuotes(String identifier) {
        if (identifier == null) return "";
        return identifier.replace("`", "").replace("\"", "").replace("'", "").trim();
    }
}
