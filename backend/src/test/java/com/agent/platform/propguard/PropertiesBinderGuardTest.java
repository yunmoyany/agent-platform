package com.agent.platform.propguard;

import com.agent.platform.config.SemanticCacheProperties;
import com.agent.platform.config.SqlToolProperties;
import com.agent.platform.service.sandbox.SandboxProperties;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Real Spring {@link Binder} binding guard for the three {@code @ConfigurationProperties} beans.
 *
 * <p>Binds a kebab-case property {@link MapConfigurationPropertySource} in-memory (no environment,
 * no DB). Locks in: comma-separated env/yml strings split into {@code List<String>}; nested
 * datasource fields bind; numeric / boolean / double fields convert; and the KB override map key
 * binds as {@link Long}.</p>
 */
class PropertiesBinderGuardTest {

    private static <T> T bind(String prefix, Class<T> type, Map<String, Object> source) {
        MapConfigurationPropertySource cps = new MapConfigurationPropertySource(new HashMap<>(source));
        return new Binder(cps).bind(prefix, type).orElseGet(() -> {
            try {
                return type.getDeclaredConstructor().newInstance();
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    @Test
    void sqlToolPropertiesBindCommaSeparatedLists() {
        Map<String, Object> source = new HashMap<>();
        source.put("app.sql-tool.enabled", "true");
        source.put("app.sql-tool.query-timeout-seconds", "7");
        source.put("app.sql-tool.slow-query-ms", "3000");
        // Env-style comma-separated strings: Spring Boot Binder must split them into List<String>.
        source.put("app.sql-tool.allowed-tables", "ai_session,ai_message,ai_document");
        source.put("app.sql-tool.masked-columns", "password,api_key,email");
        source.put("app.sql-tool.datasource.maximum-pool-size", "8");
        source.put("app.sql-tool.datasource.minimum-idle", "2");
        source.put("app.sql-tool.datasource.read-only", "false");

        SqlToolProperties props = bind("app.sql-tool", SqlToolProperties.class, source);

        assertTrue(props.isEnabled());
        assertEquals(7, props.getQueryTimeoutSeconds());
        assertEquals(3000L, props.getSlowQueryMs());
        assertEquals(List.of("ai_session", "ai_message", "ai_document"), props.getAllowedTables());
        assertEquals(List.of("password", "api_key", "email"), props.getMaskedColumns());
        assertEquals(8, props.getDatasource().getMaximumPoolSize());
        assertEquals(2, props.getDatasource().getMinimumIdle());
        assertFalse(props.getDatasource().isReadOnly());
    }

    @Test
    void sqlToolPropertiesRetainDefaultsWhenSourceEmpty() {
        SqlToolProperties props = bind("app.sql-tool", SqlToolProperties.class, new HashMap<>());

        assertTrue(props.isEnabled());
        assertEquals(SqlToolProperties.DEFAULT_QUERY_TIMEOUT_SECONDS, props.getQueryTimeoutSeconds());
        assertEquals(SqlToolProperties.DEFAULT_ALLOWED_TABLES, props.getAllowedTables());
        assertEquals(SqlToolProperties.DEFAULT_MASKED_COLUMNS, props.getMaskedColumns());
        assertNotNull(props.getDatasource());
    }

    @Test
    void sandboxPropertiesBindNumericAndStringFields() {
        Map<String, Object> source = new HashMap<>();
        source.put("app.sandbox.enabled", "true");
        source.put("app.sandbox.timeout-seconds", "20");
        source.put("app.sandbox.max-code-chars", "10000");
        source.put("app.sandbox.max-output-chars", "8000");
        source.put("app.sandbox.max-concurrent-containers", "6");
        source.put("app.sandbox.rate-limit-per-minute", "30");
        source.put("app.sandbox.pids-limit", "32");
        source.put("app.sandbox.probe-cache-seconds", "10");
        source.put("app.sandbox.memory-limit", "512m");
        source.put("app.sandbox.cpu-limit", "2.0");

        SandboxProperties props = bind("app.sandbox", SandboxProperties.class, source);

        assertTrue(props.isEnabled());
        assertEquals(20, props.getTimeoutSeconds());
        assertEquals(10000, props.getMaxCodeChars());
        assertEquals(8000, props.getMaxOutputChars());
        assertEquals(6, props.getMaxConcurrentContainers());
        assertEquals(30, props.getRateLimitPerMinute());
        assertEquals(32, props.getPidsLimit());
        assertEquals(10, props.getProbeCacheSeconds());
        assertEquals("512m", props.getMemoryLimit());
        assertEquals("2.0", props.getCpuLimit());
    }

    @Test
    void semanticCachePropertiesBindGlobalScalarFields() {
        Map<String, Object> source = new HashMap<>();
        source.put("app.semantic-cache.enabled", "false");
        source.put("app.semantic-cache.ttl-seconds", "900");
        source.put("app.semantic-cache.similarity-threshold", "0.99");
        source.put("app.semantic-cache.max-entries", "500");
        source.put("app.semantic-cache.max-per-scope", "10");
        source.put("app.semantic-cache.cache-empty-results", "false");

        SemanticCacheProperties props = bind("app.semantic-cache", SemanticCacheProperties.class, source);

        assertFalse(props.isEnabled());
        assertEquals(900L, props.getTtlSeconds());
        assertEquals(0.99, props.getSimilarityThreshold(), 1e-9);
        assertEquals(500, props.getMaxEntries());
        assertEquals(10, props.getMaxPerScope());
        assertFalse(props.isCacheEmptyResults());
    }

    @Test
    void semanticCachePropertiesBindLongKeyOverrideMap() {
        Map<String, Object> source = new HashMap<>();
        source.put("app.semantic-cache.kb-overrides.101.enabled", "false");
        source.put("app.semantic-cache.kb-overrides.102.ttl-seconds", "30");

        SemanticCacheProperties props = bind("app.semantic-cache", SemanticCacheProperties.class, source);

        assertNotNull(props.getKbOverrides());
        assertTrue(props.getKbOverrides().containsKey(101L));
        assertTrue(props.getKbOverrides().containsKey(102L));
        assertEquals(Boolean.FALSE, props.getKbOverrides().get(101L).getEnabled());
        assertEquals(30L, props.getKbOverrides().get(102L).getTtlSeconds());
    }
}
