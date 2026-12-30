package com.agent.platform.config;

import org.junit.jupiter.api.Test;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Startup secret guardrail regression tests: JWT/AES plus DB/Redis/SQL-tool read-only weak
 * defaults are rejected only when enforcement is on (or prod profile active); local dev / CI
 * with defaults stays green.
 */
class SecuritySecretStrengthCheckerTest {

    private static final String STRONG_JWT = "strong-jwt-secret-key-that-is-at-least-32-bytes-long-2026";
    private static final String STRONG_CRYPTO = "strong-aes-crypto-secret-key-at-least-32-bytes-2026";
    private static final String STRONG_DB = "StrongDbPassword#2026!random";
    private static final String STRONG_REDIS = "StrongRedisPassword#2026!random";

    private SecuritySecretStrengthChecker newChecker(boolean enforce, String... activeProfiles) {
        StandardEnvironment env = new StandardEnvironment();
        env.setActiveProfiles(activeProfiles);
        SecuritySecretStrengthChecker checker = new SecuritySecretStrengthChecker(env);
        ReflectionTestUtils.setField(checker, "enforceStrongSecrets", enforce);
        ReflectionTestUtils.setField(checker, "jwtSecret", STRONG_JWT);
        ReflectionTestUtils.setField(checker, "cryptoSecret", STRONG_CRYPTO);
        ReflectionTestUtils.setField(checker, "dbPassword", STRONG_DB);
        ReflectionTestUtils.setField(checker, "redisPassword", STRONG_REDIS);
        ReflectionTestUtils.setField(checker, "readonlyPassword", "");
        return checker;
    }

    @Test
    void skipsCheckWhenEnforceDisabledAndNonProd() {
        SecuritySecretStrengthChecker checker = newChecker(false);
        ReflectionTestUtils.setField(checker, "jwtSecret", "AgentPlatformJwtSecretKeyForHS256SignatureAtLeast64BytesLong2026!");
        ReflectionTestUtils.setField(checker, "cryptoSecret", "AgentPlatformAes256SecretKey2026");
        ReflectionTestUtils.setField(checker, "dbPassword", "AgentDb#2026!");
        ReflectionTestUtils.setField(checker, "redisPassword", "AgentRedis#2026!");
        ReflectionTestUtils.setField(checker, "readonlyPassword", "AgentReadOnly#2026!");

        assertDoesNotThrow(checker::checkSecrets);
    }

    @Test
    void rejectsWeakDbPasswordWhenEnforced() {
        SecuritySecretStrengthChecker checker = newChecker(true);
        ReflectionTestUtils.setField(checker, "dbPassword", "AgentDb#2026!");

        IllegalStateException ex = assertThrows(IllegalStateException.class, checker::checkSecrets);
        assertTrue(ex.getMessage().contains("数据库主账号密码"), ex.getMessage());
    }

    @Test
    void rejectsWeakRedisPasswordWhenEnforced() {
        SecuritySecretStrengthChecker checker = newChecker(true);
        ReflectionTestUtils.setField(checker, "redisPassword", "AgentRedis#2026!");

        IllegalStateException ex = assertThrows(IllegalStateException.class, checker::checkSecrets);
        assertTrue(ex.getMessage().contains("Redis 密码"), ex.getMessage());
    }

    @Test
    void rejectsWeakReadonlyPasswordWhenEnforced() {
        SecuritySecretStrengthChecker checker = newChecker(true);
        ReflectionTestUtils.setField(checker, "readonlyPassword", "AgentReadOnly#2026!");

        IllegalStateException ex = assertThrows(IllegalStateException.class, checker::checkSecrets);
        assertTrue(ex.getMessage().contains("只读账号密码"), ex.getMessage());
    }

    @Test
    void rejectsPublicDefaultJwtAndCryptoWhenEnforced() {
        SecuritySecretStrengthChecker checker = newChecker(true);
        ReflectionTestUtils.setField(checker, "jwtSecret", "AgentPlatformJwtSecretKeyForHS256SignatureAtLeast64BytesLong2026!");
        assertThrows(IllegalStateException.class, checker::checkSecrets);

        SecuritySecretStrengthChecker checker2 = newChecker(true);
        ReflectionTestUtils.setField(checker2, "cryptoSecret", "AgentPlatformAes256SecretKey2026");
        assertThrows(IllegalStateException.class, checker2::checkSecrets);
    }

    @Test
    void passesWithStrongSecretsAndBlankReadonlyPassword() {
        SecuritySecretStrengthChecker checker = newChecker(true);
        assertDoesNotThrow(checker::checkSecrets);
    }

    @Test
    void rejectsWeakDefaultsWhenProdProfileActiveEvenWithoutSwitch() {
        SecuritySecretStrengthChecker checker = newChecker(false, "prod");
        ReflectionTestUtils.setField(checker, "dbPassword", "AgentDb#2026!");

        assertThrows(IllegalStateException.class, checker::checkSecrets);
    }
}
