package com.agent.platform.propguard;

import com.agent.platform.propguard.PropGuardSupport.Placeholder;
import org.junit.jupiter.api.Test;
import org.springframework.core.convert.support.DefaultConversionService;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Guard for {@code @Value("${key:default}")} placeholder defaults.
 *
 * <p>Scans the backend main source tree statically (no Spring context). Verifies: placeholder keys
 * are non-empty; numeric/boolean field defaults are valid literals convertible to the declared type;
 * nested placeholders and SpEL are skipped rather than falsely flagged. Non-literal defaults are
 * left to runtime property resolution.</p>
 */
class ValuePlaceholderConsistencyTest {

    private static final Set<String> NUMERIC_OR_BOOLEAN = Set.of(
            "int", "long", "Integer", "Long", "boolean", "Boolean",
            "double", "Double", "short", "Short", "byte", "Byte", "float", "Float");

    private static final Map<String, Class<?>> CONVERT_TARGET = new HashMap<>();

    static {
        CONVERT_TARGET.put("int", Integer.class);
        CONVERT_TARGET.put("Integer", Integer.class);
        CONVERT_TARGET.put("long", Long.class);
        CONVERT_TARGET.put("Long", Long.class);
        CONVERT_TARGET.put("boolean", Boolean.class);
        CONVERT_TARGET.put("Boolean", Boolean.class);
        CONVERT_TARGET.put("double", Double.class);
        CONVERT_TARGET.put("Double", Double.class);
        CONVERT_TARGET.put("short", Short.class);
        CONVERT_TARGET.put("Short", Short.class);
        CONVERT_TARGET.put("byte", Byte.class);
        CONVERT_TARGET.put("Byte", Byte.class);
        CONVERT_TARGET.put("float", Float.class);
        CONVERT_TARGET.put("Float", Float.class);
    }

    private List<Placeholder> placeholders() throws Exception {
        return PropGuardSupport.scanPlaceholders();
    }

    @Test
    void everyPlaceholderKeyIsNonEmpty() throws Exception {
        List<Placeholder> all = placeholders();
        assertFalse(all.isEmpty(), "expected @Value/@Scheduled placeholders in main source");
        for (Placeholder p : all) {
            assertNotNull(p.key(), "placeholder key must not be null: " + p.file() + ":" + p.line());
            assertFalse(p.key().isBlank(),
                    "blank placeholder key in " + p.file() + ":" + p.line());
            assertFalse(p.key().startsWith(":"),
                    "placeholder key starts with a colon in " + p.file() + ":" + p.line());
        }
    }

    @Test
    void typedDefaultsConvertToDeclaredFieldType() throws Exception {
        List<Placeholder> all = placeholders();
        int validated = 0;
        for (Placeholder p : all) {
            if (p.fieldType() == null || !NUMERIC_OR_BOOLEAN.contains(p.fieldType())) {
                continue; // String / unresolved / method-level placeholder: nothing to convert
            }
            String def = p.defaultValue();
            if (def == null || def.isBlank() || p.nestedDefault()) {
                continue; // empty default or nested ${A:${B:default}}: deferred to runtime
            }
            if (def.contains("#{")) {
                continue; // SpEL expression, not a plain literal
            }
            Class<?> target = CONVERT_TARGET.get(p.fieldType());
            Object converted = assertDoesNotThrow(
                    () -> DefaultConversionService.getSharedInstance().convert(def.strip(), target),
                    "default '" + def + "' for " + p.key() + " (" + p.fieldType() + ") is not "
                            + "convertable to the declared type in " + p.file() + ":" + p.line());
            assertNotNull(converted, "converted default must not be null for " + p.key());
            validated++;
        }
        assertTrue(validated >= 10, "expected at least 10 numeric/boolean literal defaults to validate, got " + validated);
    }

    @Test
    void noSpelExpressionInPlainPlaceholderDefault() throws Exception {
        List<Placeholder> all = placeholders();
        for (Placeholder p : all) {
            if (p.defaultValue() != null && p.defaultValue().contains("#{")) {
                // SpEL is allowed only when the target field type is unresolved; flag it here for review
                assertNull(p.fieldType(),
                        "SpEL default on a strongly typed field " + p.key() + " in "
                                + p.file() + ":" + p.line());
            }
        }
    }

    @Test
    void placeholderKeysFollowAppNamespaceConvention() throws Exception {
        Set<String> keys = PropGuardSupport.placeholderKeys();
        for (String key : keys) {
            // Known framework server placeholder; everything else belongs under app.*
            if (key.equals("server.port")) {
                continue;
            }
            assertTrue(key.startsWith("app.") || key.startsWith("spring."),
                    "placeholder key '" + key + "' does not follow the app.* / spring.* convention");
        }
    }

    @Test
    void baselineSanity_placeholderAndPropertiesCounts() throws Exception {
        List<Placeholder> all = placeholders();
        List<PropGuardSupport.ConfigPropertiesClass> props = PropGuardSupport.scanConfigProperties();
        // Baseline recorded against main: placeholders spread across security / embedding / kb / mcp /
        // bootstrap / checkpoint / qdrant / rerank / sandbox-related services; three @ConfigurationProperties beans.
        assertTrue(all.size() >= 24, "expected >= 24 placeholders, got " + all.size());
        assertEquals(3, props.size(), "expected three @ConfigurationProperties classes");
        Set<String> prefixes = Set.of("app.sql-tool", "app.semantic-cache", "app.sandbox");
        assertEquals(prefixes, props.stream().map(PropGuardSupport.ConfigPropertiesClass::prefix).collect(java.util.stream.Collectors.toSet()));
    }
}
