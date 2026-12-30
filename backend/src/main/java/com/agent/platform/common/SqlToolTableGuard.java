package com.agent.platform.common;

import net.sf.jsqlparser.JSQLParserException;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.ExpressionVisitorAdapter;
import net.sf.jsqlparser.expression.Function;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.Statements;
import net.sf.jsqlparser.statement.select.AllColumns;
import net.sf.jsqlparser.statement.select.AllTableColumns;
import net.sf.jsqlparser.statement.select.ParenthesedSelect;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.select.SelectItem;
import net.sf.jsqlparser.statement.select.SetOperationList;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Second-layer AST table & column-masking guard for the read-only Text-to-SQL tool.
 *
 * <p>Runs <em>after</em> {@link SafeSqlValidator} has passed and normalized the statement, and
 * shares {@link SqlAstScopeWalker}'s lexical CTE scope resolution so CTE alias shadowing cannot
 * bypass the hard-deny set:</p>
 * <ul>
 *   <li>A configurable dynamic allowlist ({@code app.sql-tool.allowed-tables});</li>
 *   <li>A non-configurable hard-deny set covering tables that must never be reachable even if an
 *       operator mis-configures the allowlist: {@code sys_user} (password hashes) and
 *       {@code ai_model_provider} (encrypted vendor keys).</li>
 *   <li>Optional sensitive-column anti-bypass check: sensitive columns cannot be returned under an
 *       unmasked alias or expression label (e.g. {@code SELECT phone AS p ...}) to evade
 *       {@link SqlResultMasker}.</li>
 * </ul>
 */
public final class SqlToolTableGuard {

    /** Tables that must never be exposed through the read-only SQL tool, regardless of config. */
    public static final Set<String> HARD_DENIED_TABLES = Set.of("sys_user", "ai_model_provider");

    /** Hard-denied names normalized the same way as incoming table references. */
    private static final Set<String> HARD_DENIED_NORMALIZED = HARD_DENIED_TABLES.stream()
            .map(SqlToolTableGuard::normalizePlain)
            .collect(Collectors.toSet());

    private SqlToolTableGuard() {
    }

    public static void checkAllowed(String sql, Set<String> allowedTables) {
        checkAllowed(sql, allowedTables, null);
    }

    /**
     * Validates every physical table referenced by {@code sql} against the allowlist and the
     * hard-deny set, and (when {@code maskedColumns} is provided) verifies sensitive columns are not
     * projected under unmasked aliases or leaking expressions.
     *
     * @throws IllegalArgumentException on any violation; fails closed on parse errors.
     */
    public static void checkAllowed(String sql, Set<String> allowedTables, Set<String> maskedColumns) {
        if (sql == null || sql.isBlank()) {
            throw new IllegalArgumentException("SQL 语句不能为空");
        }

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
            throw new IllegalArgumentException("SQL 语法解析失败或包含不支持的语法", e);
        }
        if (!(stmt instanceof Select select)) {
            throw new IllegalArgumentException("仅允许执行只读 SELECT 查询语句");
        }

        SqlAstScopeWalker.walk(select, new SqlAstScopeWalker.Listener() {
            @Override
            public void onDirectPhysicalTable(Table table, PlainSelect ps) {
                String name = normalizeTable(table);
                if (HARD_DENIED_NORMALIZED.contains(name)) {
                    throw new IllegalArgumentException("敏感表禁止通过只读 SQL 访问");
                }
                if (allowedTables == null || !allowedTables.contains(name)) {
                    throw new IllegalArgumentException("表不在允许的只读分析白名单内");
                }
            }

            @Override
            public void onPlainSelect(PlainSelect ps, Set<String> visibleCtes) {
                if (maskedColumns != null && !maskedColumns.isEmpty() && ps.getSelectItems() != null) {
                    for (SelectItem<?> item : ps.getSelectItems()) {
                        checkSelectItemMasking(item, maskedColumns);
                    }
                }
            }
        });
    }

    /**
     * Derives an output-label -> source-column map for direct column projections (e.g. {@code phone AS p}
     * maps {@code "p" -> "phone"}), passed to {@link SqlResultMasker#maskRows} for driver-independent
     * second-layer masking. Simple top-level projections are sufficient here because pre-execution AST
     * masking integrity checks already block unmasked aliases on sensitive columns.
     */
    public static Map<String, String> deriveSourceColumnsByLabel(String sql) {
        Map<String, String> out = new java.util.LinkedHashMap<>();
        if (sql == null || sql.isBlank()) return out;
        try {
            Statements parsed = CCJSqlParserUtil.parseStatements(sql);
            if (parsed == null || parsed.size() != 1 || !(parsed.get(0) instanceof Select select)) return out;
            SqlAstScopeWalker.walk(select, new SqlAstScopeWalker.Listener() {
                @Override
                public void onPlainSelect(PlainSelect ps, Set<String> visibleCtes) {
                    if (ps.getSelectItems() == null) return;
                    for (SelectItem<?> item : ps.getSelectItems()) {
                        if (item == null) continue;
                        Expression expr = item.getExpression();
                        if (expr instanceof Column c && c.getColumnName() != null) {
                            String src = SqlAstScopeWalker.unquote(c.getColumnName());
                            String label;
                            if (item.getAlias() != null && item.getAlias().getName() != null
                                    && !item.getAlias().getName().isBlank()) {
                                label = SqlAstScopeWalker.unquote(item.getAlias().getName());
                            } else {
                                label = src;
                            }
                            out.putIfAbsent(label, src);
                        }
                    }
                }
            });
        } catch (Exception ignored) {
            // Best-effort second-layer mapping only; execution path already passed strict guards.
        }
        return out;
    }

    /**
     * Enforces that a projected sensitive column cannot be returned under an output label that
     * {@link SqlResultMasker} will not mask.
     */
    private static void checkSelectItemMasking(SelectItem<?> item, Set<String> maskedColumns) {
        if (item == null) return;
        Expression expr = item.getExpression();
        if (expr == null || expr instanceof AllColumns || expr instanceof AllTableColumns) {
            // SELECT * returns real column labels; SqlResultMasker masks them by name.
            return;
        }

        String outputLabel;
        if (item.getAlias() != null && item.getAlias().getName() != null
                && !item.getAlias().getName().isBlank()) {
            outputLabel = SqlAstScopeWalker.unquote(item.getAlias().getName());
        } else if (expr instanceof Column c) {
            outputLabel = SqlAstScopeWalker.unquote(c.getColumnName());
        } else {
            outputLabel = null; // expressions without explicit alias get DB-generated label
        }

        if (outputLabel != null && maskedColumns.contains(SqlResultMasker.normalize(outputLabel))) {
            // Result key is a masked column name, so SqlResultMasker will mask every row's value.
            return;
        }

        // Pure COUNT(col) returns only a row count and cannot leak secret content.
        if (expr instanceof Function f && f.getName() != null
                && "count".equalsIgnoreCase(SqlAstScopeWalker.unquote(f.getName()))) {
            return;
        }

        Set<String> referencedColumns = new HashSet<>();
        collectReferencedColumnNames(expr, referencedColumns);
        for (String col : referencedColumns) {
            if (maskedColumns.contains(col)) {
                throw new IllegalArgumentException("敏感列不能以别名或表达式重命名绕过脱敏，请直接使用原始列名查询");
            }
        }
    }

    /** Collects normalized physical column names referenced in an expression (including subqueries). */
    private static void collectReferencedColumnNames(Expression expr, Set<String> out) {
        expr.accept(new ExpressionVisitorAdapter<Object>() {
            @Override
            public <S> Object visit(Column column, S context) {
                if (column.getColumnName() != null) {
                    out.add(SqlResultMasker.normalize(SqlAstScopeWalker.unquote(column.getColumnName())));
                }
                return super.visit(column, context);
            }

            @Override
            public <S> Object visit(ParenthesedSelect ps, S context) {
                collectSelectColumns(ps, out);
                return null;
            }

            @Override
            public <S> Object visit(Select s, S context) {
                collectSelectColumns(s, out);
                return null;
            }
        }, null);
    }

    private static void collectSelectColumns(Select sel, Set<String> out) {
        if (sel == null) return;
        if (sel instanceof PlainSelect ps) {
            List<Expression> exprs = new ArrayList<>();
            if (ps.getSelectItems() != null) {
                for (SelectItem<?> item : ps.getSelectItems()) {
                    if (item != null && item.getExpression() != null) exprs.add(item.getExpression());
                }
            }
            if (ps.getWhere() != null) exprs.add(ps.getWhere());
            if (ps.getHaving() != null) exprs.add(ps.getHaving());
            for (Expression e : exprs) collectReferencedColumnNames(e, out);
        } else if (sel instanceof ParenthesedSelect psel) {
            collectSelectColumns(psel.getSelect(), out);
        } else if (sel instanceof SetOperationList sol && sol.getSelects() != null) {
            for (Select branch : sol.getSelects()) collectSelectColumns(branch, out);
        }
    }

    /** Normalizes a table reference: drops schema prefix, quotes, case, underscores and hyphens. */
    private static String normalizeTable(Table table) {
        String raw = table.getName();
        if (raw == null || raw.isBlank()) {
            raw = table.getFullyQualifiedName();
        }
        if (raw == null) {
            return "";
        }
        int dot = raw.lastIndexOf('.');
        if (dot >= 0) {
            raw = raw.substring(dot + 1);
        }
        return normalizePlain(raw);
    }

    private static String normalizePlain(String raw) {
        return raw.replace("`", "").replace("\"", "").replace("'", "")
                .replace("_", "").replace("-", "").replace(" ", "")
                .trim().toLowerCase(Locale.ROOT);
    }
}
