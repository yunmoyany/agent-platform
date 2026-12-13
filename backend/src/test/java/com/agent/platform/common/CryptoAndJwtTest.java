package com.agent.platform.common;

import com.agent.platform.security.JwtUtil;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CryptoAndJwtTest {

    @Test
    void shouldEncryptAndDecryptWithUniqueIv() {
        CryptoUtil crypto = new CryptoUtil("UnitTestSecretKey1234567890");
        String raw = "sk-test-secret-api-key-987654";
        String enc1 = crypto.encrypt(raw);
        String enc2 = crypto.encrypt(raw);

        assertNotEquals(enc1, enc2, "GCM encryption must generate unique IVs");
        assertTrue(enc1.startsWith("enc::"));
        assertEquals(raw, crypto.decrypt(enc1));
        assertEquals(raw, crypto.decrypt(enc2));
        assertEquals("sk-t****7654", CryptoUtil.maskSecret(raw));
    }

    @Test
    void shouldIssueAndVerifyJwtClaims() {
        JwtUtil jwt = new JwtUtil("UnitTestJwtSecretKeyMustBeLongEnoughForHS256Signature", 3600);
        String token = jwt.generateToken(42L, "alice", "ADMIN");
        var claims = jwt.parseClaims(token);
        var user = jwt.toAuthUser(claims);

        assertEquals(42L, user.getUserId());
        assertEquals("alice", user.getUsername());
        assertEquals("ADMIN", user.getRole());
        assertNotNull(user.getJti());
    }
}
