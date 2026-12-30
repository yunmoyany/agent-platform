package com.agent.platform.common;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Regression tests for the SSRF hardening: IPv4-mapped/compatible IPv6, non-dotted IPv4 literals,
 * CGNAT/private ranges, and fail-closed DNS resolution.
 */
class SafeUrlSecurityFixTest {

    @Test
    void blocksIpv4MappedLoopbackIpv6() {
        // Non-builtin path: mapped loopback must be rejected even though the host resolves to 127.0.0.1.
        assertThrows(IllegalArgumentException.class,
                () -> SafeUrlValidator.validateMcpEndpoint("http://[::ffff:127.0.0.1]:8083/actuator/prometheus"));
        assertThrows(IllegalArgumentException.class,
                () -> SafeUrlValidator.validateModelBaseUrl("http://[::ffff:7f00:1]:9000/v1", "CUSTOM"));
    }

    @Test
    void blocksNonDottedIpv4Literals() {
        // 2130706433 = 127.0.0.1 decimal; 0x7f000001 = 127.0.0.1 hex; 017700000001 = 127.0.0.1 octal
        assertThrows(IllegalArgumentException.class,
                () -> SafeUrlValidator.validateMcpEndpoint("http://2130706433:6379/"));
        assertThrows(IllegalArgumentException.class,
                () -> SafeUrlValidator.validateMcpEndpoint("http://0x7f000001:6379/"));
        assertThrows(IllegalArgumentException.class,
                () -> SafeUrlValidator.validateMcpEndpoint("http://017700000001:6379/"));
    }

    @Test
    void blocksPrivateCgnatLinkLocalAndMulticastRanges() {
        assertThrows(IllegalArgumentException.class,
                () -> SafeUrlValidator.validateModelBaseUrl("http://172.16.0.10/v1", "CUSTOM"));
        assertThrows(IllegalArgumentException.class,
                () -> SafeUrlValidator.validateModelBaseUrl("http://172.31.255.254/v1", "CUSTOM"));
        assertThrows(IllegalArgumentException.class,
                () -> SafeUrlValidator.validateModelBaseUrl("http://100.64.0.1/v1", "CUSTOM"));
        assertThrows(IllegalArgumentException.class,
                () -> SafeUrlValidator.validateModelBaseUrl("http://169.254.169.254/latest/meta-data/", "CUSTOM"));
        assertThrows(IllegalArgumentException.class,
                () -> SafeUrlValidator.validateModelBaseUrl("http://224.0.0.1/v1", "CUSTOM"));
    }

    @Test
    void rejectsUnresolvableHostnameFailClosed() {
        assertThrows(IllegalArgumentException.class,
                () -> SafeUrlValidator.validateMcpEndpoint("http://nonexistent-host-abcdef.invalid/"));
    }

    @Test
    void rejectsReservedInvalidAndLocalhostSuffixesRegardlessOfDns() {
        // RFC 2606 / RFC 6761 reserved suffixes must be rejected by name, not via DNS: local fake-IP / wildcard
        // resolvers (e.g. Clash fake-ip pool in 198.18.0.0/16) answer A records even for .invalid names, and
        // blocking 198.18.0.0/15 by IP would break real public domains on those proxy setups.
        assertThrows(IllegalArgumentException.class,
                () -> SafeUrlValidator.validateMcpEndpoint("http://anything-at-all.invalid:8080/sse"));
        assertThrows(IllegalArgumentException.class,
                () -> SafeUrlValidator.validateMcpEndpoint("http://api.localhost:8080/sse"));
    }

    @Test
    void preservesNarrowExemptions() {
        // Local Ollama on loopback / default port stays allowed for the OLLAMA provider type.
        assertDoesNotThrow(() -> SafeUrlValidator.validateModelBaseUrl("http://127.0.0.1:11434", "OLLAMA"));
        assertDoesNotThrow(() -> SafeUrlValidator.validateModelBaseUrl("http://localhost:11434", "OLLAMA"));
        // Built-in loopback MCP endpoint stays allowed.
        assertDoesNotThrow(() -> SafeUrlValidator.validateMcpEndpoint("http://127.0.0.1:8083/api/mcp-builtin/rpc"));
    }
}
