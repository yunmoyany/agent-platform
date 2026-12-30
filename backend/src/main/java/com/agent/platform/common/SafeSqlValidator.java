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
import net.sf.jsqlparser.statement.select.FromItem;
import net.sf.jsqlparser.statement.select.Join;
import net.sf.jsqlparser.statement.select.Limit;
import net.sf.jsqlparser.statement.select.Offset;
import net.sf.jsqlparser.statement.select.ParenthesedSelect;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.select.WithItem;
import net.sf.jsqlparser.util.TablesNamesFinder;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * AST-level SQL security & multi-tenant row-level isolation guardrail backed by JSqlParser 5.2:
 *   1. Rejects comments, stacked statements, and any non-SELECT AST (blocks all DDL/DML/DCL)
 *   2. Rejects locking reads (FOR UPDATE / SHARE) and SELECT INTO OUTFILE/table
 *   3. Walks the full AST (subqueries, UNIONs, WITH CTEs) to:
 *        - Block dangerous/side-effect functions (SLEEP, BENCHMARK, LOAD_FILE, GET_LOCK, etc.)
 *        - Block cross-schema / system-schema access (e.g. mysql.user, information_schema.*)
 *        - Enforce strict allowlist across all physical tables
 *   4. Automatically rewrites every PlainSelect touching tenant-scoped tables to inject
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
        } catch (JSQLParserException e) {
            throw new IllegalArgumentException("SQL 语法解析失败或包含不支持的危险语法: " + e.getMessage(), e);
        }

        if (!(stmt instanceof Select select)) {
            throw new IllegalArgumentException("仅允许执行只读 SELECT 查询语句（已拦截非查询语句）");
        }

        // 2. Reject locking reads (FOR UPDATE / FOR SHARE)
        if (select.getForMode() != null || select.getForUpdateTable() != null) {
            throw new IllegalArgumentException("禁止在只读分析查询中使用加锁读（FOR UPDATE / SHARE）");
        }

        // 3. Collect CTE aliases so legitimate WITH names are distinguished from physical tables
        Set<String> cteNames = new HashSet<>();
        List<WithItem<?>> withItems = select.getWithItemsList();
        if (withItems != null) {
            for (WithItem<?> item : withItems) {
                // A CTE body must itself be a read-only SELECT. Reject INSERT/UPDATE/DELETE/VALUES
                // bodies here before the visitor traversal, where JSqlParser would otherwise
                // ClassCastException a non-select parenthesized statement.
                if (!(item.getParenthesedStatement() instanceof ParenthesedSelect)) {
                    throw new IllegalArgumentException("WITH 子句仅允许包含只读 SELECT 查询语句");
                }
                if (item.getAlias() != null && item.getAlias().getName() != null) {
                    cteNames.add(stripQuotes(item.getAlias().getName()).toLowerCase(Locale.ROOT));
                }
            }
        }

        // 4. Deep AST traversal: verify every PlainSelect, Function, and Table; collect PlainSelects for tenant rewrite
        AtomicInteger physicalTableCount = new AtomicInteger(0);
        List<PlainSelect> visitedPlainSelects = new ArrayList<>();

        TablesNamesFinder<Void> astGuard = new TablesNamesFinder<>() {
            @Override
            public <S> Void visit(PlainSelect plainSelect, S context) {
                if (plainSelect.getIntoTables() != null && !plainSelect.getIntoTables().isEmpty()) {
                    throw new IllegalArgumentException("禁止使用 SELECT INTO 写入或导出数据");
                }
                if (plainSelect.getForMode() != null || plainSelect.getForUpdateTable() != null) {
                    throw new IllegalArgumentException("禁止在只读分析查询中使用加锁读（FOR UPDATE / SHARE）");
                }
                visitedPlainSelects.add(plainSelect);
                return super.visit(plainSelect, context);
            }

            @Override
            public <S> Void visit(Function function, S context) {
                if (function.getName() != null) {
                    String raw = stripQuotes(function.getName());
                    // Strip schema/qualifier prefix (e.g. `mysql.sleep` -> `sleep`) so the blocklist
                    // cannot be evaded by qualifying the function name.
                    int dot = raw.lastIndexOf('.');
                    String fn = (dot >= 0 ? raw.substring(dot + 1) : raw).toLowerCase(Locale.ROOT);
                    if (FORBIDDEN_FUNCTIONS.contains(fn)) {
                        throw new IllegalArgumentException("检测到禁止的高危函数: " + function.getName());
                    }
                }
                return super.visit(function, context);
            }

            @Override
            public <S> Void visit(Table table, S context) {
                String schema = table.getSchemaName();
                if (schema != null && !schema.isBlank()) {
                    throw new IllegalArgumentException("禁止跨库或指定 Schema 查询: " + table.getFullyQualifiedName());
                }
                String name = stripQuotes(table.getName()).toLowerCase(Locale.ROOT);
                if (!cteNames.contains(name)) {
                    if (!ALLOWED_TABLES.contains(name)) {
                        throw new IllegalArgumentException("表 `" + name + "` 不在允许的只读分析白名单内: " + ALLOWED_TABLES);
                    }
                    physicalTableCount.incrementAndGet();
                }
                return super.visit(table, context);
            }
        };
        astGuard.getTables(stmt);

        if (physicalTableCount.get() == 0) {
            throw new IllegalArgumentException("SELECT 查询必须指定白名单中的分析表");
        }

        // 5. AST-level Multi-Tenant Row Isolation: inject `<qualifier>.user_id = <tenantUserId>` into every PlainSelect
        for (PlainSelect ps : visitedPlainSelects) {
            injectTenantPredicate(ps, cteNames, tenantUserId, requireTenantForScopedTables);
        }

        // 6. Enforce safe LIMIT (<= 50) and OFFSET (<= 1000) directly on the AST, both on the
        // top-level statement and on every nested PlainSelect (derived tables, JOIN/IN/EXISTS subqueries).
        enforceAstLimitAndOffset(select);
        for (PlainSelect ps : visitedPlainSelects) {
            enforceAstLimitAndOffset(ps);
        }
        return select.toString();
    }

    private static void injectTenantPredicate(PlainSelect ps, Set<String> cteNames,
                                              Long tenantUserId, boolean requireTenantForScopedTables) {
        List<Table> directTables = new ArrayList<>();
        collectDirectTable(ps.getFromItem(), directTables);
        if (ps.getJoins() != null) {
            for (Join join : ps.getJoins()) {
                collectDirectTable(join.getFromItem(), directTables);
            }
        }

        Expression combinedTenantFilter = null;
        for (Table t : directTables) {
            String rawName = stripQuotes(t.getName()).toLowerCase(Locale.ROOT);
            if (cteNames.contains(rawName) || !TENANT_SCOPED_TABLES.contains(rawName)) {
                continue;
            }
            if (tenantUserId == null) {
                if (requireTenantForScopedTables) {
                    throw new IllegalArgumentException("访问多租户分析表 `" + rawName + "` 缺少租户身份上下文");
                }
                continue;
            }
            String qualifier = (t.getAlias() != null && t.getAlias().getName() != null && !t.getAlias().getName().isBlank())
                    ? stripQuotes(t.getAlias().getName())
                    : rawName;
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

    private static void collectDirectTable(FromItem item, List<Table> out) {
        if (item instanceof Table t) {
            out.add(t);
        }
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
            // Normalizes LIMIT ALL / LIMIT NULL / expression row counts to a fresh safe LIMIT 50
            Limit safeLimit = new Limit().withRowCount(new LongValue(MAX_ROWS));
            if (limit.getOffset() instanceof LongValue ov && ov.getValue() >= 0) {
                safeLimit.setOffset(ov);
            }
            select.setLimit(safeLimit);
        }
    }

    /**
     * Applies the same LIMIT/OFFSET caps to a nested PlainSelect (derived table, subquery).
     * Unlike the top-level statement, a missing LIMIT is left as-is (the outer row cap already
     * bounds the result set); an explicit oversized OFFSET is rejected and an oversized row count
     * is clamped to {@link #MAX_ROWS}.
     */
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

    /**
     * Replaces quoted string literals / quoted identifiers with spaces of identical length so lexical
     * checks for comments, statement separators and file-export keywords never misfire on literal data
     * such as {@code 'A--B;C'} while still inspecting every character outside quotes.
     */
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
