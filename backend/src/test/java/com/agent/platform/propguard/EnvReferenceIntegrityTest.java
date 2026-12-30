package com.agent.platform.propguard;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Guard for environment-variable reference completeness, aligned with the tolerance rules of
 * {@code scripts/validate-env-compose.mjs}: a variable referenced by {@code application.yml} is OK
 * when it is listed in {@code .env.example}, injected into the compose {@code backend} service, or
 * covered by an app-side default in the yml placeholder. A variable with neither would be empty in a
 * fresh deployment.
 */
class EnvReferenceIntegrityTest {

    /** Compose-only infrastructure keys, mirroring the mjs {@code INFRA_ENV_KEYS} whitelist. */
    private static final Set<String> INFRA_ENV_KEYS = Set.of("TZ", "JAVA_OPTS");

    @Test
    void everyYmlEnvVarIsCoveredByExampleComposeOrDefault() throws Exception {
        Map<String, Boolean> referenced = PropGuardSupport.ymlEnvVars();
        Set<String> example = PropGuardSupport.envExampleKeys();
        Set<String> compose = PropGuardSupport.composeBackendEnvKeys();
        assertFalse(referenced.isEmpty(), "expected env vars referenced in application.yml");

        ArrayList<String> uncovered = new ArrayList<>();
        for (Map.Entry<String, Boolean> entry : referenced.entrySet()) {
            String name = entry.getKey();
            boolean inExample = example.contains(name);
            boolean inCompose = compose.contains(name);
            boolean hasDefault = Boolean.TRUE.equals(entry.getValue());
            if (!inExample && !inCompose && !hasDefault) {
                uncovered.add(name);
            }
        }
        assertTrue(uncovered.isEmpty(),
                "env vars referenced in yml but absent from .env.example / compose backend and without "
                        + "an app-side default: " + uncovered);
    }

    @Test
    void composeBackendEnvKeysAreReferencedByYml() throws Exception {
        Map<String, Boolean> referenced = PropGuardSupport.ymlEnvVars();
        Set<String> compose = PropGuardSupport.composeBackendEnvKeys();
        assertFalse(compose.isEmpty(), "compose backend environment block must be parsed");
        ArrayList<String> ghost = new ArrayList<>();
        for (String key : compose) {
            if (INFRA_ENV_KEYS.contains(key)) {
                continue;
            }
            if (!referenced.containsKey(key)) {
                ghost.add(key);
            }
        }
        assertTrue(ghost.isEmpty(),
                "compose backend injects keys the yml never reads (legacy env vars): " + ghost);
    }

    @Test
    void envVarNamingIsUppercaseSnakeCase() throws Exception {
        for (String name : PropGuardSupport.ymlEnvVars().keySet()) {
            assertTrue(name.matches("[A-Z0-9_]+"),
                    "env var name '" + name + "' must be UPPER_SNAKE_CASE");
        }
    }

    @Test
    void baselineSanity_envCoverageCounts() throws Exception {
        Map<String, Boolean> referenced = PropGuardSupport.ymlEnvVars();
        Set<String> example = PropGuardSupport.envExampleKeys();
        Set<String> compose = PropGuardSupport.composeBackendEnvKeys();
        assertTrue(referenced.size() >= 20, "expected >= 20 referenced env vars, got " + referenced.size());
        assertTrue(example.size() >= 20, "expected .env.example to list >= 20 keys, got " + example.size());
        assertTrue(compose.size() >= 15, "expected compose backend to inject >= 15 keys, got " + compose.size());
    }

    @Test
    void secretsListedInExample() throws Exception {
        // Key secrets must be documented in .env.example so fresh deployments know to override them.
        Set<String> example = PropGuardSupport.envExampleKeys();
        for (String secret : Set.of("JWT_SECRET", "CRYPTO_SECRET", "SQL_READONLY_DB_PASSWORD")) {
            assertTrue(example.contains(secret), secret + " should be listed in .env.example");
        }
    }
}
