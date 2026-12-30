package com.agent.platform.common;

import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Proves why regex deny-list masking of IllegalArgumentException is insufficient and verifies
 * whitelist-only constant responses plus non-leaky UnsafeUrlException guidance.
 */
class UrlGuardWhitelistHardeningTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @Test
    void arbitraryTableNamesAndColumnsAreNeverEchoed() {
        ResponseEntity<Result<Void>> resp = handler.handleIllegalArg(new IllegalArgumentException(
                "表 `internal_billing_detail` 不在只读白名单内，涉及列 `tenant_secret_no`"));
        assertEquals(400, resp.getBody().getCode());
        assertFalse(resp.getBody().getMessage().contains("internal_billing_detail"));
        assertFalse(resp.getBody().getMessage().contains("tenant_secret_no"));
    }

    @Test
    void ipv6NonStandardPortsAndInternalHostnamesAreNeverEchoed() {
        ResponseEntity<Result<Void>> resp = handler.handleIllegalArg(new IllegalArgumentException(
                "连接 http://[::1]:6379 或 https://redis-prod.internal:8443 失败"));
        String msg = resp.getBody().getMessage();
        assertFalse(msg.contains("6379"));
        assertFalse(msg.contains("8443"));
        assertFalse(msg.contains("::1"));
        assertFalse(msg.contains("redis-prod.internal"));
    }

    @Test
    void schemeWhitelistReturnsFixedConstantWithoutEchoingAttackerSuffix() {
        ResponseEntity<Result<Void>> resp = handler.handleIllegalArg(new IllegalArgumentException(
                "仅允许 http / https 协议，已拦截: jdbc:mysql://db:3306/extra"));
        assertEquals("仅允许 http / https 协议", resp.getBody().getMessage());
    }

    @Test
    void unsafeUrlExceptionIsHandledWithSpecificSafeGuidanceAndRemainsIllegalArgument() {
        UnsafeUrlException ex = assertThrows(UnsafeUrlException.class,
                () -> SafeUrlValidator.validateMcpEndpoint("file:///etc/passwd"));
        assertInstanceOf(IllegalArgumentException.class, ex);

        ResponseEntity<Result<Void>> resp = handler.handleUnsafeUrl(ex);
        assertEquals(400, resp.getStatusCode().value());
        assertEquals("仅允许 http / https 协议", resp.getBody().getMessage());
    }

    @Test
    void unsafeUrlRejectionsNeverContainInternalHostPortOrCredentials() {
        String[][] cases = {
                {"http://192.168.99.77:9200/admin", "192.168.99.77"},
                {"http://192.168.99.77:9200/admin", "9200"},
                {"http://user:secretpass@mysql:3306/db", "secretpass"},
                {"http://user:secretpass@mysql:3306/db", "mysql:3306"},
                {"http://127.0.0.1:9999/v1", "9999"}
        };
        for (String[] c : cases) {
            UnsafeUrlException ex = assertThrows(UnsafeUrlException.class, () -> {
                if (c[0].contains("9999")) {
                    SafeUrlValidator.validateModelBaseUrl(c[0], "OLLAMA");
                } else {
                    SafeUrlValidator.validateMcpEndpoint(c[0]);
                }
            });
            assertFalse(ex.getMessage().contains(c[1]), "Leaked sensitive token " + c[1] + " in " + ex.getMessage());
        }
    }
}
