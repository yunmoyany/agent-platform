package com.agent.platform.config;

import org.junit.jupiter.api.Test;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Common weak-password / case-insensitive shipped-default regression for
 * {@link SecuritySecretStrengthChecker}.
 */
class SecretStrengthCommonWeakPasswordTest {

    private static final String STRONG_JWT = "strong-jwt-secret-key-that-is-at-least-32-bytes-long-2026";
    private static final String STRONG_CRYPTO = "strong-aes-crypto-secret-key-at-least-32-bytes-2026";
    private static final String STRONG_DB = "StrongDbPassword#2026!random";
    private static final String STRONG_REDIS = "StrongRedisPassword#2026!random";

    private SecuritySecretStrengthChecker newChecker() {
        StandardEnvironment env = new StandardEnvironment();
        SecuritySecretStrengthChecker checker = new SecuritySecretStrengthChecker(env);
        ReflectionTestUtils.setField(checker, "enforceStrongSecrets", true);
        ReflectionTestUtils.setField(checker, "jwtSecret", STRONG_JWT);
        ReflectionTestUtils.setField(checker, "cryptoSecret", STRONG_CRYPTO);
        ReflectionTestUtils.setField(checker, "dbPassword", STRONG_DB);
        ReflectionTestUtils.setField(checker, "redisPassword", STRONG_REDIS);
        ReflectionTestUtils.setField(checker, "readonlyPassword", "");
        return checker;
    }

    @Test
    void commonWeakJwtAndCryptoSecretsRejected() {
        SecuritySecretStrengthChecker jwt = newChecker();
        ReflectionTestUtils.setField(jwt, "jwtSecret", "password123");
        assertThrows(IllegalStateException.class, jwt::checkSecrets);

        SecuritySecretStrengthChecker crypto = newChecker();
        ReflectionTestUtils.setField(crypto, "cryptoSecret", "Admin");
        assertThrows(IllegalStateException.class, crypto::checkSecrets);
    }

    @Test
    void commonWeakDbRedisAndReadonlyPasswordsRejectedCaseInsensitive() {
        SecuritySecretStrengthChecker db = newChecker();
        ReflectionTestUtils.setField(db, "dbPassword", "123456");
        IllegalStateException dbEx = assertThrows(IllegalStateException.class, db::checkSecrets);
        assertTrue(dbEx.getMessage().contains("数据库主账号密码"));

        SecuritySecretStrengthChecker redis = newChecker();
        ReflectionTestUtils.setField(redis, "redisPassword", "Qwerty");
        assertThrows(IllegalStateException.class, redis::checkSecrets);

        SecuritySecretStrengthChecker readonly = newChecker();
        ReflectionTestUtils.setField(readonly, "readonlyPassword", "Admin123");
        assertThrows(IllegalStateException.class, readonly::checkSecrets);
    }

    @Test
    void caseVariantOfShippedDbDefaultIsRejected() {
        SecuritySecretStrengthChecker checker = newChecker();
        ReflectionTestUtils.setField(checker, "dbPassword", "agentdb#2026!");
        assertThrows(IllegalStateException.class, checker::checkSecrets);
    }

    @Test
    void strongSecretsStillPass() {
        assertDoesNotThrow(newChecker()::checkSecrets);
    }
}
