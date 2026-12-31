package com.agent.platform.config;

import com.agent.platform.common.SafeSqlValidator;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;

/**
 * Dedicated read-only datasource wiring for the built-in Text-to-SQL tool.
 *
 * <p>Two guardrails are kept explicitly compatible with the rest of the application:</p>
 * <ul>
 *   <li>The primary {@link JdbcTemplate} is re-declared here as {@code @Primary}, because Spring
 *       Boot's {@code JdbcTemplateAutoConfiguration} is conditional on a missing {@code JdbcTemplate}
 *       bean — registering the dedicated read-only template would otherwise suppress the primary one
 *       and break every business injector by-type.</li>
 *   <li>The SQL tool's {@link TransactionTemplate} wraps a locally instantiated
 *       {@link DataSourceTransactionManager} that is NOT exposed as a {@code PlatformTransactionManager}
 *       bean. Otherwise Spring Boot's transaction auto-configuration would back off and the primary
 *       datasource's AOP {@code @Transactional} proxies would lose their transaction manager.</li>
 *   <li>Because {@code sqlToolTxTemplate} is itself a {@code TransactionOperations} bean, Spring
 *       Boot's {@code TransactionAutoConfiguration#transactionTemplate} backs off via
 *       {@code @ConditionalOnMissingBean(TransactionOperations.class)}. We therefore re-declare the
 *       {@code @Primary transactionTemplate} explicitly against the primary {@code transactionManager},
 *       so future by-type {@code TransactionTemplate}/{@code TransactionOperations} injections get
 *       Boot's default read-write {@code PROPAGATION_REQUIRED} semantics instead of silently
 *       receiving the SQL tool's read-only {@code REQUIRES_NEW} template.</li>
 * </ul>
 */
@Slf4j
@Configuration
@EnableConfigurationProperties({SqlToolProperties.class, DataSourceProperties.class})
public class SqlToolDataSourceConfig {

    /**
     * Primary business {@link DataSource} (bean name {@code dataSource}, matching Boot's convention).
     *
     * <p><b>Why this must be declared explicitly</b>: {@code sqlToolDataSource} below is itself a
     * user-defined {@code DataSource} bean definition, which causes Spring Boot's
     * {@code DataSourceAutoConfiguration} ({@code @ConditionalOnMissingBean(DataSource.class)}) to back
     * off completely. Without this bean, the container would contain only {@code sqlToolDataSource} as
     * a {@code DataSource} — causing its own {@code primaryDataSource} parameter to self-inject in a
     * cycle and misrouting MyBatis/Flyway onto the read-only account.</p>
     */
    @Primary
    @Bean(name = "dataSource")
    @ConfigurationProperties("spring.datasource.hikari")
    public DataSource dataSource(DataSourceProperties properties) {
        return properties.initializeDataSourceBuilder().build();
    }

    /**
     * Primary JdbcTemplate bound to the primary datasource, preserving the original by-type injection
     * semantics for {@code HealthController}, {@code BuiltinMcpController} and other business consumers.
     */
    @Primary
    @Bean(name = "jdbcTemplate")
    public JdbcTemplate primaryJdbcTemplate(@Qualifier("dataSource") DataSource dataSource) {
        return new JdbcTemplate(dataSource);
    }

    /**
     * Dedicated read-only datasource. When the feature is disabled or the dedicated username is
     * blank, the primary datasource is returned unchanged (the SQL tool then runs inside its own
     * read-only transaction on the primary pool) instead of failing startup.
     */
    @Bean(name = "sqlToolDataSource")
    public DataSource sqlToolDataSource(SqlToolProperties properties,
                                       @Qualifier("dataSource") DataSource primaryDataSource) {
        SqlToolProperties.Datasource ds = properties.getDatasource();
        boolean dedicated = properties.isEnabled()
                && ds.getUsername() != null && !ds.getUsername().isBlank();

        if (!dedicated) {
            log.info("SQL tool dedicated read-only datasource disabled or username not configured; "
                    + "falling back to primary datasource (read-only transaction mode only).");
            return primaryDataSource;
        }

        HikariConfig pool = new HikariConfig();
        if (ds.getUrl() != null && !ds.getUrl().isBlank()) {
            pool.setJdbcUrl(ds.getUrl());
        } else if (primaryDataSource instanceof HikariDataSource primaryHikari) {
            pool.setJdbcUrl(primaryHikari.getJdbcUrl());
        }
        pool.setUsername(ds.getUsername());
        pool.setPassword(ds.getPassword());
        pool.setDriverClassName(ds.getDriverClassName());
        pool.setMaximumPoolSize(ds.getMaximumPoolSize());
        pool.setMinimumIdle(ds.getMinimumIdle());
        pool.setConnectionTimeout(ds.getConnectionTimeout());
        pool.setMaxLifetime(ds.getMaxLifetime());
        pool.setReadOnly(ds.isReadOnly());
        pool.setPoolName("sql-tool-readonly-pool");
        // Do not force a physical connection at startup: the pool connects lazily on first query so
        // environments without a reachable MySQL (e.g. unit-test slices) still start cleanly.
        pool.setInitializationFailTimeout(-1);
        log.info("SQL tool dedicated read-only pool provisioned for user '{}' (maxPoolSize={}).",
                ds.getUsername(), ds.getMaximumPoolSize());
        return new HikariDataSource(pool);
    }

    /**
     * Read-only JdbcTemplate for the SQL tool, with a clamped per-statement query timeout and a
     * hard row-count backstop (mirroring the AST {@code LIMIT} cap).
     */
    @Bean(name = "sqlToolJdbcTemplate")
    public JdbcTemplate sqlToolJdbcTemplate(@Qualifier("sqlToolDataSource") DataSource dataSource,
                                           SqlToolProperties properties) {
        JdbcTemplate template = new JdbcTemplate(dataSource);
        template.setQueryTimeout(properties.safeQueryTimeoutSeconds());
        template.setMaxRows(SafeSqlValidator.MAX_ROWS);
        return template;
    }

    /**
     * Primary general-purpose {@link TransactionTemplate} with the exact semantics of Spring Boot's
     * {@code TransactionAutoConfiguration#transactionTemplate}: read-write, {@code PROPAGATION_REQUIRED},
     * bound to the primary business {@code transactionManager} (never the SQL tool's local manager).
     *
     * <p>Declared explicitly because {@code sqlToolTxTemplate} is a {@code TransactionOperations} bean
     * and would otherwise suppress Boot's auto-configured template, leaving the read-only
     * {@code REQUIRES_NEW} template as the sole by-type candidate.</p>
     */
    @Primary
    @Bean(name = "transactionTemplate")
    public TransactionTemplate transactionTemplate(
            @Qualifier("transactionManager") PlatformTransactionManager transactionManager) {
        return new TransactionTemplate(transactionManager);
    }

    /**
     * Read-only transaction template used only by the SQL tool: {@code PROPAGATION_REQUIRES_NEW},
     * read-only, bounded by the clamped query timeout. The local transaction manager is never
     * registered as a top-level {@code PlatformTransactionManager} bean.
     */
    @Bean(name = "sqlToolTxTemplate")
    public TransactionTemplate sqlToolTxTemplate(@Qualifier("sqlToolDataSource") DataSource dataSource,
                                                SqlToolProperties properties) {
        DataSourceTransactionManager transactionManager = new DataSourceTransactionManager(dataSource);
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setReadOnly(true);
        template.setTimeout(properties.safeQueryTimeoutSeconds());
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return template;
    }
}
