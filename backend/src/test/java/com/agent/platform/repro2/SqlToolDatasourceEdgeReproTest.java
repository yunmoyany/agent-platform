package com.agent.platform.repro2;

import com.agent.platform.config.SqlToolDataSourceConfig;
import com.agent.platform.config.SqlToolProperties;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * SQL 只读数据源配置边界补充测试（原 SqlToolDataSourceConfigTest 未覆盖的边界）。
 *
 * <p>口径：直接调用配置类公开 Bean 方法，断言回退条件、只读标记、超时模板与 URL 继承行为；
 * 不起真实连接（Hikari 懒加载）。</p>
 */
@Timeout(value = 20)
class SqlToolDatasourceEdgeReproTest {

    private final SqlToolDataSourceConfig config = new SqlToolDataSourceConfig();

    @Test
    @DisplayName("回退: username 为纯空白字符串时同样回退主数据源，不建专用池")
    void blankWhitespaceUsernameFallsBackToPrimary() {
        SqlToolProperties props = new SqlToolProperties();
        props.getDatasource().setUsername("   ");
        DataSource primary = mock(DataSource.class);

        assertSame(primary, config.sqlToolDataSource(props, primary));
    }

    @Test
    @DisplayName("护栏: 显式 readOnly=false 时专用池不得被强制标记只读")
    void explicitReadOnlyFalseIsHonored() {
        SqlToolProperties props = new SqlToolProperties();
        props.getDatasource().setUrl("jdbc:mysql://localhost:3306/agent_platform?useSSL=false");
        props.getDatasource().setUsername("agent_readwrite");
        props.getDatasource().setReadOnly(false);

        HikariDataSource ds = (HikariDataSource) config.sqlToolDataSource(props, mock(DataSource.class));
        try {
            assertFalse(ds.isReadOnly(), "操作人显式关闭 readOnly 时必须尊重该设置");
            assertEquals("agent_readwrite", ds.getUsername());
        } finally {
            ds.close();
        }
    }

    @Test
    @DisplayName("超时: 负数 queryTimeout 不应导致模板构造失败（Spring 语义: 负数=不设超时/默认）")
    void negativeQueryTimeoutDoesNotBreakTemplates() {
        SqlToolProperties props = new SqlToolProperties();
        props.setQueryTimeoutSeconds(-1);

        JdbcTemplate jdbcTemplate = assertDoesNotThrow(
                () -> config.sqlToolJdbcTemplate(mock(DataSource.class), props));
        TransactionTemplate txTemplate = assertDoesNotThrow(
                () -> config.sqlToolTxTemplate(mock(DataSource.class), props));
        assertNotNull(jdbcTemplate);
        assertNotNull(txTemplate);
    }

    @Test
    @DisplayName("继承: 专用池未配置 URL 时继承主 Hikari 数据源 URL")
    void blankUrlInheritsPrimaryHikariUrl() {
        SqlToolProperties props = new SqlToolProperties();
        props.getDatasource().setUsername("agent_readonly");

        HikariDataSource primary = new HikariDataSource();
        primary.setJdbcUrl("jdbc:mysql://primary-host:3306/agent_platform?useSSL=false");

        HikariDataSource dedicated = (HikariDataSource) config.sqlToolDataSource(props, primary);
        try {
            assertEquals("jdbc:mysql://primary-host:3306/agent_platform?useSSL=false",
                    dedicated.getJdbcUrl(), "未配置 URL 时应继承主池 URL");
        } finally {
            dedicated.close();
            primary.close();
        }
    }
}
