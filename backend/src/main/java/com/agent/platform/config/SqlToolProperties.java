package com.agent.platform.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration properties for the Text-to-SQL dedicated read-only data source.
 *
 * <p>Bound under prefix {@code app.sql-tool}. When the dedicated read-only username is not
 * explicitly configured (or {@code enabled=false}), the SQL tool safely falls back to the
 * primary datasource in read-only transaction mode instead of failing startup.</p>
 */
@ConfigurationProperties(prefix = "app.sql-tool")
public class SqlToolProperties {

    /** Whether to provision a dedicated read-only connection pool for the SQL tool. */
    private boolean enabled = true;

    /** Read-only query timeout (seconds) applied to both the JDBC template and the transaction. */
    private int queryTimeoutSeconds = 5;

    /** Dedicated read-only datasource settings. */
    private Datasource datasource = new Datasource();

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public int getQueryTimeoutSeconds() {
        return queryTimeoutSeconds;
    }

    public void setQueryTimeoutSeconds(int queryTimeoutSeconds) {
        this.queryTimeoutSeconds = queryTimeoutSeconds;
    }

    public Datasource getDatasource() {
        return datasource;
    }

    public void setDatasource(Datasource datasource) {
        this.datasource = datasource;
    }

    /** Per-datasource connection pool settings for the dedicated read-only pool. */
    public static class Datasource {

        /** JDBC URL; defaults to the primary database URL when left blank. */
        private String url;

        /** Dedicated read-only username; blank means "fall back to primary datasource". */
        private String username;

        /** Dedicated read-only password. */
        private String password;

        /** JDBC driver class name. */
        private String driverClassName = "com.mysql.cj.jdbc.Driver";

        /** Hikari maximum pool size. */
        private int maximumPoolSize = 4;

        /** Hikari minimum idle connections. */
        private int minimumIdle = 1;

        /** Hikari connection acquisition timeout in milliseconds. */
        private long connectionTimeout = 5000L;

        /** Hikari maximum connection lifetime in milliseconds. */
        private long maxLifetime = 1_800_000L;

        /** Whether connections handed out by the pool are marked read-only. */
        private boolean readOnly = true;

        public String getUrl() {
            return url;
        }

        public void setUrl(String url) {
            this.url = url;
        }

        public String getUsername() {
            return username;
        }

        public void setUsername(String username) {
            this.username = username;
        }

        public String getPassword() {
            return password;
        }

        public void setPassword(String password) {
            this.password = password;
        }

        public String getDriverClassName() {
            return driverClassName;
        }

        public void setDriverClassName(String driverClassName) {
            this.driverClassName = driverClassName;
        }

        public int getMaximumPoolSize() {
            return maximumPoolSize;
        }

        public void setMaximumPoolSize(int maximumPoolSize) {
            this.maximumPoolSize = maximumPoolSize;
        }

        public int getMinimumIdle() {
            return minimumIdle;
        }

        public void setMinimumIdle(int minimumIdle) {
            this.minimumIdle = minimumIdle;
        }

        public long getConnectionTimeout() {
            return connectionTimeout;
        }

        public void setConnectionTimeout(long connectionTimeout) {
            this.connectionTimeout = connectionTimeout;
        }

        public long getMaxLifetime() {
            return maxLifetime;
        }

        public void setMaxLifetime(long maxLifetime) {
            this.maxLifetime = maxLifetime;
        }

        public boolean isReadOnly() {
            return readOnly;
        }

        public void setReadOnly(boolean readOnly) {
            this.readOnly = readOnly;
        }
    }
}
