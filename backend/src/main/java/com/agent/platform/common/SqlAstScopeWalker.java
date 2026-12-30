package com.agent.platform.common;

import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.ExpressionVisitorAdapter;
import net.sf.jsqlparser.expression.Function;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.ParenthesedStatement;
import net.sf.jsqlparser.statement.select.FromItem;
import net.sf.jsqlparser.statement.select.Join;
import net.sf.jsqlparser.statement.select.Limit;
import net.sf.jsqlparser.statement.select.OrderByElement;
import net.sf.jsqlparser.statement.select.ParenthesedSelect;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.select.SelectItem;
import net.sf.jsqlparser.statement.select.SetOperationList;
import net.sf.jsqlparser.statement.select.WithItem;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Scope-aware AST walker for SQL SELECT statements shared by {@link SafeSqlValidator} and
 * {@link SqlToolTableGuard}.
 *
 * <p>Key invariant: CTE aliases follow <em>lexical SQL scoping</em>, not a flat statement-wide set:</p>
 * <ul>
 *   <li>A CTE alias is visible in the main query body and in <em>later</em> CTE bodies of the same
 *       WITH clause (and in nested subqueries inside that scope);</li>
 *   <li>A non-recursive CTE alias is NOT visible inside its own body (MySQL resolves a self-reference
 *       there to a physical table of the same name);</li>
 *   <li>A forward reference to a later-declared CTE alias inside an earlier CTE body is likewise a
 *       <em>physical table</em> reference;</li>
 *   <li>Only {@code WITH RECURSIVE} CTEs see their own alias inside their body as a CTE reference.</li>
 * </ul>
 * Treating CTE names as a flat pre-collected set previously let attackers write
 * {@code WITH a AS (SELECT * FROM ai_message), ai_message AS (SELECT 1 AS id) SELECT * FROM a}
 * and bypass both table allowlists and tenant {@code user_id} predicates.
 */
final class SqlAstScopeWalker {

    private SqlAstScopeWalker() {
    }

    interface Listener {
        default void onPlainSelect(PlainSelect ps, Set<String> visibleCtes) {
        }

        /** Invoked only for physical (non-CTE) {@code Table} nodes directly in {@code ps} FROM / JOIN. */
        default void onDirectPhysicalTable(Table table, PlainSelect ps) {
        }

        default void onFunction(Function function) {
        }
    }

    static void walk(Select root, Listener listener) {
        walkSelect(root, Set.of(), listener);
    }

    static String unquote(String identifier) {
        if (identifier == null) return "";
        return identifier.replace("`", "").replace("\"", "").trim();
    }

    private static String cteKey(String alias) {
        return unquote(alias).toLowerCase(Locale.ROOT);
    }

    private static void walkSelect(Select sel, Set<String> outerCtes, Listener listener) {
        if (sel == null) return;

        Set<String> scope = new LinkedHashSet<>(outerCtes);
        List<WithItem<?>> withItems = sel.getWithItemsList();
        if (withItems != null && !withItems.isEmpty()) {
            for (WithItem<?> item : withItems) {
                if (item == null || item.getAlias() == null || item.getAlias().getName() == null) {
                    throw new IllegalArgumentException("WITH 子句中的 CTE 必须具有合法名称");
                }
                String alias = cteKey(item.getAlias().getName());
                ParenthesedStatement bodyStmt = item.getParenthesedStatement();
                if (!(bodyStmt instanceof Select bodySelect)) {
                    throw new IllegalArgumentException("WITH 子句仅允许包含只读 SELECT 查询语句");
                }
                Set<String> bodyScope = new LinkedHashSet<>(scope);
                if (item.isRecursive()) {
                    bodyScope.add(alias);
                }
                walkSelect(bodySelect, bodyScope, listener);
                // Only after its body has been validated does the CTE alias become visible.
                scope.add(alias);
            }
        }

        if (sel instanceof PlainSelect ps) {
            walkPlainSelect(ps, scope, listener);
        } else if (sel instanceof ParenthesedSelect psel) {
            if (psel.getSelect() != null) {
                walkSelect(psel.getSelect(), scope, listener);
            }
        } else if (sel instanceof SetOperationList sol) {
            List<Select> branches = sol.getSelects();
            if (branches == null || branches.isEmpty()) {
                throw new IllegalArgumentException("集合查询必须包含 SELECT 分支");
            }
            for (Select branch : branches) {
                walkSelect(branch, scope, listener);
            }
        } else {
            // Reject VALUES-only selects, TABLE <t> shorthand, piped FROM queries, etc. (fail closed).
            throw new IllegalArgumentException("不支持的只读 SELECT 结构（仅支持 SELECT / 子查询 / UNION / WITH）");
        }

        // ORDER BY / LIMIT expressions on this Select level (can contain scalar subqueries or functions)
        List<OrderByElement> orderBy = sel.getOrderByElements();
        if (orderBy != null) {
            for (OrderByElement ob : orderBy) {
                if (ob != null) walkExpr(ob.getExpression(), scope, listener);
            }
        }
        Limit limit = sel.getLimit();
        if (limit != null) {
            walkExpr(limit.getRowCount(), scope, listener);
            walkExpr(limit.getOffset(), scope, listener);
        }
    }

    private static void walkPlainSelect(PlainSelect ps, Set<String> scope, Listener listener) {
        listener.onPlainSelect(ps, Set.copyOf(scope));

        List<FromItem> fromItems = new java.util.ArrayList<>();
        if (ps.getFromItem() != null) fromItems.add(ps.getFromItem());
        if (ps.getJoins() != null) {
            for (Join join : ps.getJoins()) {
                if (join == null) continue;
                FromItem right = join.getFromItem() != null ? join.getFromItem() : join.getRightItem();
                if (right != null) fromItems.add(right);
            }
        }

        for (FromItem item : fromItems) {
            if (item instanceof Table t) {
                String tName = unquote(t.getName()).toLowerCase(Locale.ROOT);
                // If schema-qualified (db.table), it is NEVER a CTE alias reference.
                boolean hasSchema = t.getSchemaName() != null && !t.getSchemaName().isBlank();
                if (hasSchema || !scope.contains(tName)) {
                    listener.onDirectPhysicalTable(t, ps);
                }
            } else if (item instanceof Select subSelect) {
                walkSelect(subSelect, scope, listener);
            } else {
                // LateralView handled by caller checks; anything else (VALUES, TABLE shorthand) is rejected.
                throw new IllegalArgumentException("不支持的 FROM 子句结构（仅允许白名单物理表或 SELECT 子查询）");
            }
        }

        if (ps.getSelectItems() != null) {
            for (SelectItem<?> item : ps.getSelectItems()) {
                if (item != null) walkExpr(item.getExpression(), scope, listener);
            }
        }
        walkExpr(ps.getWhere(), scope, listener);
        walkExpr(ps.getHaving(), scope, listener);
        walkExpr(ps.getQualify(), scope, listener);
        if (ps.getJoins() != null) {
            for (Join join : ps.getJoins()) {
                if (join == null) continue;
                Collection<Expression> ons = join.getOnExpressions();
                if (ons != null) {
                    for (Expression on : ons) walkExpr(on, scope, listener);
                }
            }
        }
        if (ps.getGroupBy() != null) {
            walkExpr(ps.getGroupBy().getGroupByExpressions(), scope, listener);
        }
    }

    private static void walkExpr(Expression expr, Set<String> scope, Listener listener) {
        if (expr == null) return;
        expr.accept(new ExpressionVisitorAdapter<Object>() {
            @Override
            public <S> Object visit(ParenthesedSelect ps, S context) {
                walkSelect(ps, scope, listener);
                return null;
            }

            @Override
            public <S> Object visit(Select s, S context) {
                walkSelect(s, scope, listener);
                return null;
            }

            @Override
            public <S> Object visit(Function function, S context) {
                listener.onFunction(function);
                return super.visit(function, context);
            }
        }, null);
    }
}
