package com.agent.platform.propguard;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Guard that every {@code app.*} key written in {@code application.yml} is actually consumed by
 * backend code — either an {@code @Value} placeholder or a {@code @ConfigurationProperties} field.
 *
 * <p>A yml key that no code reads is a silent misconfiguration: operators edit it expecting an
 * effect, but the app keeps its default. Framework / third-party prefixes ({@code spring.},
 * {@code management.}, {@code mybatis-plus.}, ...) are skipped because their consumers live in the
 * framework. Known, already-reported drift keys are listed in {@link #KNOWN_PHANTOM_KEYS} and do not
 * fail the build; any newly surfaced unconsumed key fails this guard.</p>
 */
class YmlPropertyConsistencyTest {

    /**
     * Known drift recorded against main: these yml keys have no backend reader (top-K / threshold
     * defaults are hardcoded in {@code AgentService} instead). Reported to the coordinator; kept
     * here so future drift appears as a new failure rather than a quiet merge.
     */
    private static final Set<String> KNOWN_PHANTOM_KEYS = Set.of(
            "app.kb.default-top-k",
            "app.kb.default-score-threshold");

    private Set<String> consumableKeys() throws Exception {
        Set<String> out = new LinkedHashSet<>();
        out.addAll(PropGuardSupport.placeholderKeys());
        List<PropGuardSupport.ConfigPropertiesClass> props = PropGuardSupport.scanConfigProperties();
        for (PropGuardSupport.ConfigPropertiesClass cp : props) {
            out.addAll(cp.propertyPaths());
        }
        return out;
    }

    /** Map-key subtree prefixes: {@code kb-overrides.<kbId>.<field>} binds into the Map property. */
    private static final Set<String> MAP_PROPERTY_PREFIXES = Set.of(
            "app.semantic-cache.kb-overrides.");

    private boolean consumed(String ymlKey, Set<String> consumable) {
        if (consumable.contains(ymlKey)) {
            return true;
        }
        for (String prefix : MAP_PROPERTY_PREFIXES) {
            if (ymlKey.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    @Test
    void applicationYmlLoadsWithAppSubtree() throws Exception {
        Map<String, Object> yml = PropGuardSupport.flattenAppYml();
        assertFalse(yml.isEmpty(), "application.yml must parse into a non-empty property tree");
        assertTrue(yml.keySet().stream().anyMatch(k -> k.startsWith("app.")),
                "application.yml must contain an app.* configuration subtree");
    }

    @Test
    void everyAppYmlKeyIsConsumedByCode() throws Exception {
        Map<String, Object> yml = PropGuardSupport.flattenAppYml();
        Set<String> consumable = consumableKeys();
        List<String> unconsumed = new ArrayList<>();
        for (String key : yml.keySet()) {
            if (!key.startsWith("app.")) {
                continue;
            }
            if (key.startsWith("management.")) {
                continue;
            }
            if (!consumed(key, consumable)) {
                unconsumed.add(key);
            }
        }
        List<String> unexpected = unconsumed.stream()
                .filter(k -> !KNOWN_PHANTOM_KEYS.contains(k))
                .sorted()
                .toList();
        assertTrue(unexpected.isEmpty(),
                "yml keys consumed by no backend code (possible typo / ghost config): " + unexpected
                        + " | known drift: " + unconsumed);
    }

    @Test
    void knownPhantomKeysAreStillReported() throws Exception {
        Map<String, Object> yml = PropGuardSupport.flattenAppYml();
        for (String phantom : KNOWN_PHANTOM_KEYS) {
            assertTrue(yml.containsKey(phantom),
                    "known phantom key " + phantom + " disappeared from yml; remove it from the whitelist");
        }
    }

    @Test
    void frameworkPrefixesAreSkippedNotFlagged() throws Exception {
        Map<String, Object> yml = PropGuardSupport.flattenAppYml();
        for (String prefix : PropGuardSupport.SKIP_YML_PREFIXES) {
            assertTrue(yml.keySet().stream().anyMatch(k -> k.startsWith(prefix)),
                    "expected framework subtree " + prefix + " in yml");
        }
    }

    @Test
    void configurationPropertiesCoverExpectedYmlBlocks() throws Exception {
        List<PropGuardSupport.ConfigPropertiesClass> props = PropGuardSupport.scanConfigProperties();
        Map<String, Object> yml = PropGuardSupport.flattenAppYml();
        for (PropGuardSupport.ConfigPropertiesClass cp : props) {
            assertFalse(cp.propertyPaths().isEmpty(),
                    "properties class " + cp.prefix() + " must expose field paths");
            // app.sql-tool and app.semantic-cache blocks are written in yml; sandbox defaults live in code
            if (cp.prefix().equals("app.sql-tool") || cp.prefix().equals("app.semantic-cache")) {
                assertTrue(yml.keySet().stream().anyMatch(k -> k.startsWith(cp.prefix() + ".")),
                        "yml should configure prefix " + cp.prefix());
            }
        }
    }

    @Test
    void propertiesFieldPathsUseKebabCase() throws Exception {
        List<PropGuardSupport.ConfigPropertiesClass> props = PropGuardSupport.scanConfigProperties();
        for (PropGuardSupport.ConfigPropertiesClass cp : props) {
            for (String path : cp.propertyPaths()) {
                assertFalse(path.matches(".*[A-Z].*"),
                        "property path '" + path + "' must be kebab-case, camelCase leaked through");
            }
        }
    }
}
