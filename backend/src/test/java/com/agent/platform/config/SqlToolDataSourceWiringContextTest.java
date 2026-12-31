package com.agent.platform.config;

import com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration;
import com.zaxxer.hikari.HikariDataSource;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceTransactionManagerAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.JdbcTemplateAutoConfiguration;
import org.springframework.boot.autoconfigure.transaction.TransactionAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Real container wiring regression guard for the production startup crash observed when both a
 * business datasource and a dedicated Text-to-SQL read-only datasource coexist:
 *
 * <ul>
 *   <li>{@code DataSourceAutoConfiguration} must not leave us without a primary {@code dataSource} bean;</li>
 *   <li>{@code sqlToolDataSource} must inject {@code dataSource} (never itself in a cycle);</li>
 *   <li>MyBatis {@link SqlSessionFactory}, {@link PlatformTransactionManager} and the primary
 *       {@link JdbcTemplate} must all bind to the primary business datasource, NOT the read-only pool.</li>
 * </ul>
 *
 * <p>Hikari {@code initialization-fail-timeout=-1} keeps pool creation lazy so this wiring check does
 * not require a live MySQL socket (live end-to-end startup is verified separately on the server).</p>
 */
class SqlToolDataSourceWiringContextTest {

    @Configuration(proxyBeanMethods = false)
    @MapperScan("com.agent.platform.mapper")
    static class MapperScanConfig {
    }

    private ApplicationContextRunner baseRunner() {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                        DataSourceAutoConfiguration.class,
                        JdbcTemplateAutoConfiguration.class,
                        DataSourceTransactionManagerAutoConfiguration.class,
                        TransactionAutoConfiguration.class,
                        MybatisPlusAutoConfiguration.class))
                .withUserConfiguration(SqlToolDataSourceConfig.class, MapperScanConfig.class)
                .withPropertyValues(
                        "spring.datasource.url=jdbc:mysql://127.0.0.1:3306/agent_platform?useSSL=false",
                        "spring.datasource.username=agent",
                        "spring.datasource.password=primary-pass",
                        "spring.datasource.driver-class-name=com.mysql.cj.jdbc.Driver",
                        "spring.datasource.hikari.initialization-fail-timeout=-1",
                        "spring.sql.init.mode=never");
    }

    @Test
    void dedicatedReadonlyPoolCoexistsWithPrimaryWithoutCycle() {
        baseRunner()
                .withPropertyValues(
                        "app.sql-tool.enabled=true",
                        "app.sql-tool.datasource.username=agent_readonly",
                        "app.sql-tool.datasource.password=readonly-pass",
                        "app.sql-tool.datasource.url=jdbc:mysql://127.0.0.1:3306/agent_platform?useSSL=false")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasBean("dataSource");
                    assertThat(context.getBeanFactory().getBeanDefinition("dataSource").isPrimary()).isTrue();

                    DataSource primary = context.getBean("dataSource", DataSource.class);
                    DataSource readonly = context.getBean("sqlToolDataSource", DataSource.class);
                    assertThat(context.getBean(DataSource.class)).isSameAs(primary);
                    assertThat(readonly).isNotSameAs(primary);
                    assertThat(readonly).isInstanceOf(HikariDataSource.class);
                    assertThat(((HikariDataSource) readonly).getUsername()).isEqualTo("agent_readonly");
                    assertThat(((HikariDataSource) primary).getUsername()).isEqualTo("agent");

                    SqlSessionFactory sqlSessionFactory = context.getBean(SqlSessionFactory.class);
                    assertThat(sqlSessionFactory.getConfiguration().getEnvironment().getDataSource()).isSameAs(primary);

                    JdbcTemplate jdbcTemplate = context.getBean(JdbcTemplate.class);
                    assertThat(jdbcTemplate.getDataSource()).isSameAs(primary);
                    assertThat(context.getBean("sqlToolJdbcTemplate", JdbcTemplate.class).getDataSource()).isSameAs(readonly);

                    PlatformTransactionManager txManager = context.getBean(PlatformTransactionManager.class);
                    assertThat(txManager).isInstanceOf(org.springframework.jdbc.datasource.DataSourceTransactionManager.class);
                    assertThat(((org.springframework.jdbc.datasource.DataSourceTransactionManager) txManager).getDataSource())
                            .isSameAs(primary);

                    // TransactionAutoConfiguration#transactionTemplate backs off on TransactionOperations;
                    // the explicit @Primary business template must restore Boot's default by-type semantics.
                    TransactionTemplate primaryTxTemplate = context.getBean(TransactionTemplate.class);
                    assertThat(primaryTxTemplate)
                            .isSameAs(context.getBean("transactionTemplate", TransactionTemplate.class))
                            .isSameAs(context.getBean(TransactionOperations.class))
                            .isNotSameAs(context.getBean("sqlToolTxTemplate", TransactionTemplate.class));
                    assertThat(context.getBeanFactory().getBeanDefinition("transactionTemplate").isPrimary()).isTrue();
                    assertThat(context.getBeanFactory().getBeanNamesForType(TransactionTemplate.class))
                            .containsExactlyInAnyOrder("transactionTemplate", "sqlToolTxTemplate");
                    assertThat(primaryTxTemplate.isReadOnly()).isFalse();
                    assertThat(primaryTxTemplate.getPropagationBehavior())
                            .isEqualTo(TransactionDefinition.PROPAGATION_REQUIRED);
                    assertThat(ReflectionTestUtils.getField(primaryTxTemplate, "transactionManager"))
                            .isSameAs(txManager);
                });
    }

    @Test
    void fallbackModeUsesSinglePrimaryPoolWithoutCycle() {
        baseRunner()
                .withPropertyValues(
                        "app.sql-tool.enabled=true",
                        "app.sql-tool.datasource.username=")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    DataSource primary = context.getBean("dataSource", DataSource.class);
                    assertThat(context.getBean("sqlToolDataSource", DataSource.class)).isSameAs(primary);
                    assertThat(context.getBean(SqlSessionFactory.class).getConfiguration().getEnvironment().getDataSource())
                            .isSameAs(primary);
                });
    }
}
