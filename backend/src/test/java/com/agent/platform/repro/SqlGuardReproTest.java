package com.agent.platform.repro;

import com.agent.platform.common.SafeSqlValidator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 对抗性回归测试：SQL 护栏（SafeSqlValidator）行为级契约。
 *
 * <p>对应审计报告：security-data.md B7（嵌套子查询/派生表 LIMIT/OFFSET 未做 AST 限额）、
 * B8（高危函数黑名单未覆盖 schema 限定 / 引号变体）、B9（分号/注释符号纯文本扫描误伤合法字面量）、
 * B10（自连接 / 相关子查询的多租户隔离覆盖）。</p>
 *
 * <p>断言面向公开契约：只对 validateForTenant/validateAndNormalize 的返回 SQL 或抛出的
 * 业务/非法参数异常做行为断言，不绑定任何私有方法名或内部字段。修复者可以选择拒绝（抛异常）
 * 或截断（改写 SQL），只要最终语义满足护栏契约即可。</p>
 */
@Timeout(value = 20)
class SqlGuardReproTest {

    // ---------- B7: 嵌套子查询 / 派生表中的 LIMIT、OFFSET 必须被限额 ----------

    /**
     * B7：派生表（JOIN 子查询）中携带超大 OFFSET，护栏必须拒绝或把偏移量收敛到安全上限内。
     * 复现条件：顶层 PlainSelect 没有 OFFSET，现有实现只校验顶层 select.getOffset()，
     * 嵌套 PlainSelect 里的 OFFSET 999999 被完全忽略。
     * 正确行为：深分页/大结果集在任何一层都不允许绕过 1000 偏移上限。
     */
    @Test
    @DisplayName("B7: 派生表内超大 OFFSET 不得绕过 AST 限额")
    void nestedDerivedTableLargeOffsetMustBeBlockedOrClamped() {
        String sql = "SELECT s.title FROM ai_session s " +
                "JOIN (SELECT id, session_id, content FROM ai_message ORDER BY id LIMIT 100000 OFFSET 999999) m " +
                "ON s.id = m.session_id";
        assertRejectedOrClamped(sql, 7L, "999999", "100000");
    }

    /**
     * B7：相关子查询中携带无界/超大 LIMIT，护栏同样必须限额。
     */
    @Test
    @DisplayName("B7: 相关子查询内超大 LIMIT 不得绕过 AST 限额")
    void nestedSubqueryLargeLimitMustBeBlockedOrClamped() {
        String sql = "SELECT title FROM ai_session WHERE id IN " +
                "(SELECT session_id FROM ai_message ORDER BY id LIMIT 100000)";
        assertRejectedOrClamped(sql, 7L, "100000");
    }

    // ---------- B8: 高危函数黑名单必须覆盖 schema 限定 / 引号 / 大小写变体 ----------

    /**
     * B8：schema 限定写法 `mysql.sleep(5)` 不得绕过函数黑名单。
     * 现有实现只把函数名 stripQuotes 后与纯小写名集合比对，带前缀的名字失配。
     */
    @Test
    @DisplayName("B8: schema 限定的 sleep 函数必须被拦截")
    void schemaQualifiedForbiddenFunctionMustBeBlocked() {
        assertThrows(IllegalArgumentException.class,
                () -> SafeSqlValidator.validateAndNormalize("SELECT mysql.sleep(5) FROM demo_city"));
    }

    /**
     * B8：反引号引号包裹的 `sleep`(1) 不得绕过函数黑名单。
     */
    @Test
    @DisplayName("B8: 引号包裹的 sleep 函数必须被拦截")
    void quotedForbiddenFunctionMustBeBlocked() {
        assertThrows(IllegalArgumentException.class,
                () -> SafeSqlValidator.validateAndNormalize("SELECT `sleep`(1) FROM demo_city"));
    }

    // ---------- B9: 合法字符串字面量中的注释/分号符号不得被原始文本扫描误伤 ----------

    /**
     * B9：字面量字符串里出现 `--`、`;` 属于合法内容，护栏不应在 AST 解析前凭子串匹配误杀。
     * 正确行为：包含这类字符的普通查询可以通过校验，返回 SQL 中原字面量仍被保留。
     */
    @Test
    @DisplayName("B9: 字符串字面量中的 -- 与分号不得被误判为注释/多语句")
    void legitimateLiteralWithCommentLikeCharsMustBeAccepted() {
        String sql = "SELECT name FROM demo_city WHERE name = 'A--B;C'";
        String out = assertDoesNotThrow(() -> SafeSqlValidator.validateAndNormalize(sql));
        assertTrue(out.contains("A--B;C"), "合法字面量必须保留在校验后的 SQL 中: " + out);
    }

    // ---------- B10: 自连接 / 相关子查询的多租户隔离 ----------

    /**
     * B10：同表自连接时，两个别名都必须注入 user_id 谓词，不能只隔离其中一侧。
     */
    @Test
    @DisplayName("B10: 自连接两侧别名都必须带上租户谓词")
    void selfJoinBothAliasesMustBeTenantIsolated() {
        String sql = "SELECT a.title FROM ai_session a JOIN ai_session b ON a.id = b.id";
        String out = SafeSqlValidator.validateForTenant(sql, 7L);
        assertTrue(out.contains("a.user_id = 7"), "自连接别名 a 缺少租户谓词: " + out);
        assertTrue(out.contains("b.user_id = 7"), "自连接别名 b 缺少租户谓词: " + out);
    }

    /**
     * B10：相关子查询内的租户表也必须注入 user_id 谓词。
     */
    @Test
    @DisplayName("B10: 相关子查询中的租户表必须被隔离")
    void correlatedSubqueryTableMustBeTenantIsolated() {
        String sql = "SELECT title FROM ai_session WHERE id IN " +
                "(SELECT session_id FROM ai_message WHERE role = 'user')";
        String out = SafeSqlValidator.validateForTenant(sql, 11L);
        assertTrue(out.contains("ai_session.user_id = 11"), "外层会话表缺少租户谓词: " + out);
        assertTrue(out.contains("ai_message.user_id = 11"), "子查询消息表缺少租户谓词: " + out);
    }

    // ---------- 正向守护：合法只读查询与安全 LIMIT 不得被过度拦截 ----------

    /**
     * 正向用例：合法白名单表 SELECT、安全 LIMIT 必须照常通过（防止修复者把护栏改成全拒）。
     */
    @Test
    @DisplayName("正向: 合法 SELECT 与安全 LIMIT 必须保留可用")
    void legitimateSelectWithSafeLimitStillAllowed() {
        String out = SafeSqlValidator.validateForTenant(
                "SELECT tool_name FROM ai_tool_log GROUP BY tool_name LIMIT 10", 7L);
        assertTrue(out.contains("LIMIT 10"), "安全 LIMIT 必须保留: " + out);
        assertTrue(out.contains("ai_tool_log.user_id = 7"), "租户谓词必须注入: " + out);
    }

    /**
     * 共享工具方法：要么抛出拒绝异常，要么返回的 SQL 中不得保留超大分页字面量。
     */
    private void assertRejectedOrClamped(String sql, Long tenantUserId, String... forbiddenTokens) {
        String out;
        try {
            out = SafeSqlValidator.validateForTenant(sql, tenantUserId);
        } catch (IllegalArgumentException rejected) {
            return; // 护栏选择拒绝，符合契约
        }
        for (String token : forbiddenTokens) {
            assertFalse(out.contains(token),
                    "嵌套分页字面量 " + token + " 既未被拒绝也未被收敛，返回 SQL: " + out);
        }
    }
}
