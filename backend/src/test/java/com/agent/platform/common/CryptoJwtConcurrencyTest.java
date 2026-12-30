package com.agent.platform.common;

import com.agent.platform.security.JwtUtil;
import org.junit.jupiter.api.Test;

import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Concurrency and failure-mode regression for {@link CryptoUtil} and {@link JwtUtil}.
 *
 * <p>Shared Cipher / MAC / SecureRandom state would surface under concurrent load as random
 * {@code BadPaddingException} / {@code AEADBadTagException} or key reuse; these tests hammer the
 * encrypt/decrypt and JWT issue/parse paths in parallel and require every round-trip to remain
 * correct, with no exception leaking.</p>
 */
class CryptoJwtConcurrencyTest {

    @Test
    void concurrentEncryptDecryptRoundTripRemainsCorrect() throws Exception {
        CryptoUtil crypto = new CryptoUtil("ConcurrencyTestSecretKeyForAes256GcmAtLeast32Bytes!");
        int threads = 200;
        ExecutorService pool = Executors.newFixedThreadPool(16);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        ConcurrentLinkedQueue<String> failures = new ConcurrentLinkedQueue<>();
        AtomicInteger roundTrips = new AtomicInteger();

        for (int i = 0; i < threads; i++) {
            final int index = i;
            pool.submit(() -> {
                try {
                    start.await();
                    String plain = "sk-concurrent-api-key-" + index;
                    String enc = crypto.encrypt(plain);
                    assertTrue(enc.startsWith("enc::"), "ciphertext must carry the enc:: prefix");
                    assertEquals(plain, crypto.decrypt(enc), "decrypt must restore the plaintext");
                    roundTrips.incrementAndGet();
                } catch (Exception e) {
                    failures.add(e.getClass().getSimpleName() + ": " + e.getMessage());
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(10, TimeUnit.SECONDS));
        pool.shutdown();

        assertTrue(failures.isEmpty(), "concurrent encrypt/decrypt must not throw: " + failures);
        assertEquals(threads, roundTrips.get());
    }

    @Test
    void concurrentJwtIssueAndParseStaysValid() throws Exception {
        JwtUtil jwt = new JwtUtil("ConcurrencyTestJwtSecretKeyMustBeLongEnoughForHS256Signature", 3600);
        int threads = 200;
        ExecutorService pool = Executors.newFixedThreadPool(16);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        ConcurrentLinkedQueue<String> failures = new ConcurrentLinkedQueue<>();
        AtomicInteger parsed = new AtomicInteger();

        for (int i = 0; i < threads; i++) {
            final int index = i;
            pool.submit(() -> {
                try {
                    start.await();
                    String token = jwt.generateToken(42L + index, "user" + index, "USER");
                    var claims = jwt.parseClaims(token);
                    var user = jwt.toAuthUser(claims);
                    assertEquals(42L + index, user.getUserId());
                    assertEquals("user" + index, user.getUsername());
                    assertEquals("USER", user.getRole());
                    assertNotNull(user.getJti());
                    parsed.incrementAndGet();
                } catch (Exception e) {
                    failures.add(e.getClass().getSimpleName() + ": " + e.getMessage());
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(10, TimeUnit.SECONDS));
        pool.shutdown();

        assertTrue(failures.isEmpty(), "concurrent JWT issue/parse must not throw: " + failures);
        assertEquals(threads, parsed.get());
    }

    @Test
    void tamperedCiphertextThrowsInsteadOfReturningEmptyPlaintext() {
        CryptoUtil crypto = new CryptoUtil("TamperedCipherTestSecretKeyForAes256GcmAtLeast32Bytes!");

        // Corrupted GCM blob: decryption must fail loudly, not silently yield an empty string.
        IllegalStateException bad = assertThrows(IllegalStateException.class,
                () -> crypto.decrypt("enc::###not-base64###"));
        assertNotNull(bad.getMessage());
        assertTrue(bad.getMessage().contains("Decryption failed"));

        // Empty / non-prefix values keep the legacy passthrough contract.
        assertEquals("", crypto.decrypt(""));
        assertEquals("plain-value", crypto.decrypt("plain-value"));
        assertEquals("", crypto.encrypt(""));
    }
}
