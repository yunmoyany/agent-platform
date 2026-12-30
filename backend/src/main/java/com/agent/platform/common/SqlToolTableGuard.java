package com.agent.platform.common;

import net.sf.jsqlparser.JSQLParserException;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.Statements;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.select.WithItem;
import net.sf.jsqlparser.util.TablesNamesFinder;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Second-layer AST table guard for the read-only Text-to-SQL tool.
 *
 * <p>Runs <em>after</em> {@link SafeSqlValidator} has passed and normalized the statement, but
 * before any JDBC execution. It re-walks the full AST (JOINs, derived tables, IN/EXISTS
 * subqueries, WITH CTEs) and enforces:</p>
 * <ul>
 *   <li>A configurable dynamic allowlist ({@code app.sql-tool.allowed-tables});</li>
 *   <li>A non-configurable hard-deny set covering tables that must never be reachable even if an
 *       operator mis-configures the allowlist: {@code sys_user} (password hashes) and
 *       {@code ai_model_provider} (encrypted vendor keys).</li>
 * </ul>
 *
 * <p>Name matching is normalized: schema prefixes, backticks/quotes, case, underscores and
 * hyphens are ignored, so {@code agent_platform.sys_user}, {@code `SYS_USER`} and
 * {@code sys-user} are all recognized as the same sensitive table.</p>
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

    /**
     * Validates every physical table referenced by {@code sql} against the allowlist and the
     * hard-deny set. Throws {@link IllegalArgumentException} (mapped to HTTP 400 by the global
     * handler) on any violation; fails closed on parse errors.
     *
     * @param sql            the already validator-normalized read-only SELECT statement
     * @param allowedTables  normalized dynamic allowlist (see {@code SqlToolProperties#normalizedAllowedTables})
     */
    public static void checkAllowed(String sql, Set<String> allowedTables) {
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
        } catch (JSQLParserException e) {
            throw new IllegalArgumentException("SQL 语法解析失败或包含不支持的语法: " + e.getMessage(), e);
        }
        if (!(stmt instanceof Select)) {
            throw new IllegalArgumentException("仅允许执行只读 SELECT 查询语句");
        }

        Set<String> cteNames = collectCteNames((Select) stmt);

        TablesNamesFinder<Void> finder = new TablesNamesFinder<>() {
            @Override
            public <S> Void visit(Table table, S context) {
                String name = normalizeTable(table);
                if (!cteNames.contains(name)) {
                    if (HARD_DENIED_NORMALIZED.contains(name)) {
                        throw new IllegalArgumentException("敏感表禁止通过只读 SQL 访问");
                    }
                    if (allowedTables == null || !allowedTables.contains(name)) {
                        throw new IllegalArgumentException("表不在允许的只读分析白名单内");
                    }
                }
                return super.visit(table, context);
            }
        };
        finder.getTables(stmt);
    }

    private static Set<String> collectCteNames(Select select) {
        Set<String> cteNames = new HashSet<>();
        List<WithItem<?>> withItems = select.getWithItemsList();
        if (withItems != null) {
            for (WithItem<?> item : withItems) {
                if (item.getAlias() != null && item.getAlias().getName() != null) {
                    cteNames.add(normalizePlain(item.getAlias().getName()));
                }
            }
        }
        return cteNames;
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
