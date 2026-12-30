package com.agent.platform.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Configuration properties for the Text-to-SQL dedicated read-only data source.
 *
 * <p>Bound under prefix {@code app.sql-tool}. When the dedicated read-only username is not
 * explicitly configured (or {@code enabled=false}), the SQL tool safely falls back to the
 * primary datasource in read-only transaction mode instead of failing startup.</p>
 */
@ConfigurationProperties(prefix = "app.sql-tool")
public class SqlToolProperties {

    /** Default dynamic table allowlist; mirrors {@code SafeSqlValidator.ALLOWED_TABLES}. */
    public static final List<String> DEFAULT_ALLOWED_TABLES = List.of(
            "ai_session", "ai_message", "ai_knowledge_base", "ai_document",
            "ai_tool_log", "ai_agent", "ai_eval_run", "demo_city");

    /** Default sensitive columns masked in query results (normalized case/underscore match). */
    public static final List<String> DEFAULT_MASKED_COLUMNS = List.of(
            "password", "password_hash", "api_key", "api_key_enc", "apikey", "secret",
            "token", "access_key", "phone", "email", "tool_params", "tool_result");

    /** Upper safety cap on per-statement query timeout (seconds); configured values above are clamped. */
    public static final int MAX_QUERY_TIMEOUT_SECONDS = 30;

    /** Fallback query timeout (seconds) when the configured value is missing, zero or negative. */
    public static final int DEFAULT_QUERY_TIMEOUT_SECONDS = 5;

    /** Whether to provision a dedicated read-only connection pool for the SQL tool. */
    private boolean enabled = true;

    /** Read-only query timeout (seconds) applied to both the JDBC template and the transaction. */
    private int queryTimeoutSeconds = 5;

    /**
     * Dynamic physical-table allowlist enforced by the second AST guard layer, after
     * {@code SafeSqlValidator} passes. Defaults to the eight static analysis tables.
     */
    private List<String> allowedTables = new ArrayList<>(DEFAULT_ALLOWED_TABLES);

    /** Column names whose values are masked in rows returned to the LLM (normalized match). */
    private List<String> maskedColumns = new ArrayList<>(DEFAULT_MASKED_COLUMNS);

    /** Slow-query threshold in milliseconds; queries at or above it are counted and logged at WARN. */
    private long slowQueryMs = 2000L;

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

    public List<String> getAllowedTables() {
        return allowedTables;
    }

    public void setAllowedTables(List<String> allowedTables) {
        this.allowedTables = allowedTables;
    }

    public List<String> getMaskedColumns() {
        return maskedColumns;
    }

    public void setMaskedColumns(List<String> maskedColumns) {
        this.maskedColumns = maskedColumns;
    }

    public long getSlowQueryMs() {
        return slowQueryMs;
    }

    public void setSlowQueryMs(long slowQueryMs) {
        this.slowQueryMs = slowQueryMs;
    }

    /**
     * Normalized (lowercase, identifier-only) allowlist for table lookup. Schema prefixes and
     * quoting are stripped by the guard layer before matching; this set only stores plain names.
     */
    public Set<String> normalizedAllowedTables() {
        Set<String> out = new LinkedHashSet<>();
        if (allowedTables != null) {
            for (String t : allowedTables) {
                if (t != null && !t.isBlank()) {
                    out.add(normalizeIdentifier(t));
                }
            }
        }
        return out;
    }

    /**
     * Normalized masked-column set: lowercased with underscores, hyphens and spaces removed, so
     * {@code api_key}, {@code APIKEY}, {@code Api-Key} all match the configured {@code api_key}.
     */
    public Set<String> normalizedMaskedColumns() {
        Set<String> out = new LinkedHashSet<>();
        if (maskedColumns != null) {
            for (String c : maskedColumns) {
                if (c != null && !c.isBlank()) {
                    out.add(normalizeIdentifier(c));
                }
            }
        }
        return out;
    }

    /**
     * Safe per-statement query timeout: missing/zero/negative values fall back to
     * {@link #DEFAULT_QUERY_TIMEOUT_SECONDS}; values above {@link #MAX_QUERY_TIMEOUT_SECONDS}
     * are clamped so an over-large configuration cannot disable the timeout bound.
     */
    public int safeQueryTimeoutSeconds() {
        if (queryTimeoutSeconds <= 0) {
            return DEFAULT_QUERY_TIMEOUT_SECONDS;
        }
        return Math.min(queryTimeoutSeconds, MAX_QUERY_TIMEOUT_SECONDS);
    }

    private static String normalizeIdentifier(String raw) {
        return raw.replace("`", "").replace("\"", "").replace("'", "")
                .replace("_", "").replace("-", "").replace(" ", "")
                .trim().toLowerCase(Locale.ROOT);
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
