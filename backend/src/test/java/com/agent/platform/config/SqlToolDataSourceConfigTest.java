package com.agent.platform.config;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * Covers the SQL-tool datasource fallback rules, read-only pool settings, JDBC/transaction
 * template configuration, and the bean-definition invariants that keep the primary datasource
 * injection unambiguous for the rest of the application.
 */
class SqlToolDataSourceConfigTest {

    @Test
    void fallsBackToPrimaryDatasourceWhenDisabledOrUsernameBlank() {
        SqlToolDataSourceConfig config = new SqlToolDataSourceConfig();
        SqlToolProperties props = new SqlToolProperties();
        DataSource primary = mock(DataSource.class);

        // 未配置专用 username：安全回退主数据源
        assertSame(primary, config.sqlToolDataSource(props, primary));

        // 显式禁用：同样回退主数据源
        props.setEnabled(false);
        assertSame(primary, config.sqlToolDataSource(props, primary));
    }

    @Test
    void dedicatedPoolIsReadOnlyAndLazy() {
        SqlToolDataSourceConfig config = new SqlToolDataSourceConfig();
        SqlToolProperties props = new SqlToolProperties();
        props.getDatasource().setUrl("jdbc:mysql://localhost:3306/agent_platform?useSSL=false");
        props.getDatasource().setUsername("agent_readonly");
        props.getDatasource().setPassword("secret");
        DataSource primary = mock(DataSource.class);

        DataSource ds = config.sqlToolDataSource(props, primary);
        assertInstanceOf(HikariDataSource.class, ds);
        HikariDataSource hikari = (HikariDataSource) ds;
        try {
            assertTrue(hikari.isReadOnly(), "专用池连接必须标记 readOnly");
            assertEquals("agent_readonly", hikari.getUsername());
            assertEquals("sql-tool-readonly-pool", hikari.getPoolName());
            // 启动期不强制物理建连，避免无 MySQL 环境（单测切片）启动失败
            assertEquals(-1L, hikari.getInitializationFailTimeout());
        } finally {
            hikari.close();
        }
    }

    @Test
    void jdbcTemplateAppliesConfiguredQueryTimeout() {
        SqlToolDataSourceConfig config = new SqlToolDataSourceConfig();
        SqlToolProperties props = new SqlToolProperties();
        props.setQueryTimeoutSeconds(7);

        JdbcTemplate template = config.sqlToolJdbcTemplate(mock(DataSource.class), props);
        assertEquals(7, template.getQueryTimeout());
    }

    @Test
    void txTemplateIsReadOnlyRequiresNewWithTimeout() {
        SqlToolDataSourceConfig config = new SqlToolDataSourceConfig();
        SqlToolProperties props = new SqlToolProperties();
        props.setQueryTimeoutSeconds(5);

        TransactionTemplate template = config.sqlToolTxTemplate(mock(DataSource.class), props);
        assertTrue(template.isReadOnly());
        assertEquals(5, template.getTimeout());
        assertEquals(TransactionDefinition.PROPAGATION_REQUIRES_NEW,
                template.getPropagationBehavior());
    }

    @Test
    void contextKeepsPrimaryJdbcTemplateAndNoExtraTransactionManager() {
        // Do NOT manually register a stub "dataSource": the config itself must provide the primary
        // DataSource bean so a missing Boot auto-configured datasource cannot hide behind test stubs.
        org.springframework.core.env.MapPropertySource props = new org.springframework.core.env.MapPropertySource(
                "test-ds",
                java.util.Map.of(
                        "spring.datasource.url", "jdbc:mysql://127.0.0.1:3306/unused_test?useSSL=false",
                        "spring.datasource.username", "tester",
                        "spring.datasource.password", "tester-pw",
                        "spring.datasource.driver-class-name", "com.mysql.cj.jdbc.Driver",
                        "spring.datasource.hikari.initialization-fail-timeout", "-1"
                ));
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            ctx.getEnvironment().getPropertySources().addFirst(props);
            ctx.register(SqlToolDataSourceConfig.class);
            ctx.refresh();

            // Primary business DataSource exists, is named "dataSource", and wins by-type injection.
            DataSource primaryDs = ctx.getBean("dataSource", DataSource.class);
            assertSame(primaryDs, ctx.getBean(DataSource.class));
            assertTrue(ctx.getBeanFactory().getBeanDefinition("dataSource").isPrimary());
            // With no dedicated readonly username configured, sqlToolDataSource falls back to primary.
            assertSame(primaryDs, ctx.getBean("sqlToolDataSource", DataSource.class));

            // 按类型解析必须命中 @Primary 主模板，不能出现候选歧义
            JdbcTemplate primary = ctx.getBean(JdbcTemplate.class);
            assertNotNull(primary);
            assertSame(primary, ctx.getBean("jdbcTemplate", JdbcTemplate.class));
            assertSame(primaryDs, primary.getDataSource());
            assertNotNull(ctx.getBean("sqlToolJdbcTemplate", JdbcTemplate.class));
            assertNotNull(ctx.getBean("sqlToolTxTemplate", TransactionTemplate.class));

            // 不得暴露第二个 PlatformTransactionManager，避免顶替 Spring Boot 主事务管理器
            assertTrue(ctx.getBeansOfType(PlatformTransactionManager.class).isEmpty());
        }
    }
}
