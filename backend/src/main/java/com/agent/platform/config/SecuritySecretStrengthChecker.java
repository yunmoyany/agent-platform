package com.agent.platform.config;

import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.Set;

/**
 * Startup-time secret strength guardrail. When enforcement is enabled (or the active profile is
 * `prod`), refuses to start if the JWT signing secret, the AES crypto secret, the database /
 * Redis / SQL-tool read-only password is still the publicly known default shipped in source, or
 * the JWT/AES secret is shorter than 32 bytes.
 *
 * Enforcement is disabled by default so local development and CI keep working; production should
 * set {@code app.security.enforce-strong-secrets=true} (the prod profile auto-enables it).
 */
@Slf4j
@Component
public class SecuritySecretStrengthChecker {

    /** JWT/AES secrets: rejected both when they are public defaults or when shorter than 32 bytes. */
    private static final Set<String> KNOWN_PUBLIC_DEFAULTS = Set.of(
            "AgentPlatformJwtSecretKeyForHS256SignatureAtLeast64BytesLong2026!",
            "AgentPlatformAes256SecretKey2026"
    );

    /**
     * Database / Redis / SQL-tool read-only weak defaults shipped in compose and init scripts.
     * These are only checked against the public-default blacklist (no minimum-length rule); a
     * blank read-only password is the legitimate "fall back to primary datasource" state.
     */
    private static final Set<String> KNOWN_WEAK_DEFAULTS = Set.of(
            "AgentDb#2026!",
            "AgentRedis#2026!",
            "AgentReadOnly#2026!"
    );

    private final Environment environment;

    @Value("${app.security.enforce-strong-secrets:false}")
    private boolean enforceStrongSecrets = false;

    @Value("${app.security.jwt-secret:AgentPlatformJwtSecretKeyForHS256SignatureAtLeast64BytesLong2026!}")
    private String jwtSecret;

    @Value("${app.security.crypto-secret:AgentPlatformAes256SecretKey2026}")
    private String cryptoSecret;

    @Value("${spring.datasource.password:AgentDb#2026!}")
    private String dbPassword;

    @Value("${spring.data.redis.password:AgentRedis#2026!}")
    private String redisPassword;

    @Value("${app.sql-tool.datasource.password:}")
    private String readonlyPassword;

    public SecuritySecretStrengthChecker(Environment environment) {
        this.environment = environment;
    }

    @PostConstruct
    void checkSecrets() {
        boolean prodProfile = Arrays.stream(environment.getActiveProfiles()).anyMatch("prod"::equalsIgnoreCase);
        boolean enforce = enforceStrongSecrets || prodProfile;
        if (!enforce) {
            log.debug("Secret strength check skipped (enforce-strong-secrets=false, profiles={})",
                    Arrays.toString(environment.getActiveProfiles()));
            return;
        }

        requireStrongSecret(jwtSecret, "JWT 签名密钥 app.security.jwt-secret");
        requireStrongSecret(cryptoSecret, "AES 加密密钥 app.security.crypto-secret");
        requireNotWeakDefault(dbPassword, "数据库主账号密码 spring.datasource.password");
        requireNotWeakDefault(redisPassword, "Redis 密码 spring.data.redis.password");
        requireNotWeakDefault(readonlyPassword, "Text-to-SQL 只读账号密码 app.sql-tool.datasource.password");
        log.info("Secret strength check passed: JWT, crypto, DB, Redis and SQL-tool secrets are configured with non-default strong values");
    }

    private void requireStrongSecret(String secret, String label) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException(label + " 未配置，拒绝启动");
        }
        if (KNOWN_PUBLIC_DEFAULTS.contains(secret)) {
            throw new IllegalStateException(label + " 仍为源码内置公开默认值，生产环境必须通过环境变量注入强随机密钥后再启动");
        }
        if (secret.length() < 32) {
            throw new IllegalStateException(label + " 长度不足 32 字节，拒绝启动");
        }
    }

    /**
     * Weak-default check for database-style credentials. A blank value is allowed: the SQL-tool
     * read-only datasource deliberately falls back to the primary datasource when unconfigured;
     * only a known shipped weak default is rejected.
     */
    private void requireNotWeakDefault(String secret, String label) {
        if (secret == null || secret.isBlank()) {
            return;
        }
        if (KNOWN_WEAK_DEFAULTS.contains(secret)) {
            throw new IllegalStateException(label + " 仍为 compose/init 脚本内置公开弱默认值，生产环境必须通过环境变量注入强密码后再启动");
        }
    }
}
