package com.agent.platform.config;

import com.agent.platform.common.SafeSqlValidator;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * Reinforcement assertions for the SQL-tool JDBC/transaction templates: row-count backstop,
 * clamped query timeout (zero/negative/oversized), and read-only transaction flag.
 */
class SqlToolDataSourceHardeningTest {

    private final SqlToolDataSourceConfig config = new SqlToolDataSourceConfig();
    private final DataSource dataSource = mock(DataSource.class);

    @Test
    void jdbcTemplateCapsRowsAndClampsOversizedTimeout() {
        SqlToolProperties props = new SqlToolProperties();
        props.setQueryTimeoutSeconds(45); // above the 30s cap

        JdbcTemplate template = config.sqlToolJdbcTemplate(dataSource, props);

        assertEquals(SafeSqlValidator.MAX_ROWS, template.getMaxRows(),
                "JDBC 模板必须设置行数上限作为 AST LIMIT 的兜底");
        assertEquals(SqlToolProperties.MAX_QUERY_TIMEOUT_SECONDS, template.getQueryTimeout(),
                "超时超过 30 秒必须封顶");
    }

    @Test
    void jdbcTemplateFallsBackToDefaultTimeoutWhenInvalid() {
        SqlToolProperties props = new SqlToolProperties();
        props.setQueryTimeoutSeconds(0);

        JdbcTemplate template = config.sqlToolJdbcTemplate(dataSource, props);
        assertEquals(SqlToolProperties.DEFAULT_QUERY_TIMEOUT_SECONDS, template.getQueryTimeout());

        props.setQueryTimeoutSeconds(-7);
        JdbcTemplate negative = config.sqlToolJdbcTemplate(dataSource, props);
        assertEquals(SqlToolProperties.DEFAULT_QUERY_TIMEOUT_SECONDS, negative.getQueryTimeout());
    }

    @Test
    void txTemplateIsReadOnlyWithClampedTimeout() {
        SqlToolProperties props = new SqlToolProperties();
        props.setQueryTimeoutSeconds(45);

        TransactionTemplate template = config.sqlToolTxTemplate(dataSource, props);

        assertTrue(template.isReadOnly(), "SQL 工具事务必须标记只读");
        assertEquals(SqlToolProperties.MAX_QUERY_TIMEOUT_SECONDS, template.getTimeout());

        props.setQueryTimeoutSeconds(-1);
        TransactionTemplate negative = config.sqlToolTxTemplate(dataSource, props);
        assertTrue(negative.isReadOnly());
        assertEquals(SqlToolProperties.DEFAULT_QUERY_TIMEOUT_SECONDS, negative.getTimeout());
    }
}
