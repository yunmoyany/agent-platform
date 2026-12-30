package com.agent.platform.common;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.Set;

/**
 * SSRF (Server-Side Request Forgery) guardrail for user-configurable outbound endpoints
 * (Custom OpenAI-compatible Model Providers and External MCP Servers).
 *   1. Allows only `http` / `https` schemes with explicit hostnames (blocks `file://`, `gopher://`, etc.)
 *   2. Blocks Cloud Metadata endpoints (AWS/GCP 169.254.169.254, Aliyun 100.100.100.200)
 *   3. Blocks internal container/infrastructure hostnames (`mysql`, `redis`, `qdrant`, `metadata.google.internal`)
 *   4. Resolves hostnames and blocks loopback, private RFC-1918, link-local, multicast, and CGNAT (100.64.0.0/10) IPs,
 *      including IPv4-mapped/compatible IPv6 and decimal/hex/octal IPv4 literal encodings,
 *      with explicit narrow exemptions ONLY for:
 *        - Built-in MCP ops endpoint (`/api/mcp-builtin/rpc` on loopback)
 *        - Local Ollama endpoints when providerType is explicitly `OLLAMA`
 *
 *  Security notes:
 *   - DNS resolution failure for a non-IP-literal hostname is fail-closed (rejected), not silently ignored.
 *   - {@link #resolveAndValidate(String)} exposes the validated resolved addresses so callers that can
 *     pin the resolved IP at connection time can mitigate DNS rebinding (TOCTOU between check and connect).
 */
public final class SafeUrlValidator {

    private static final Set<String> BLOCKED_HOSTNAMES = Set.of(
            "mysql", "agent-mysql", "redis", "agent-redis", "qdrant", "agent-qdrant",
            "metadata", "metadata.google.internal", "instance-data", "169.254.169.254", "100.100.100.200"
    );

    private SafeUrlValidator() {
    }

    public static void validateModelBaseUrl(String rawUrl, String providerType) {
        boolean allowLocalOllama = "OLLAMA".equalsIgnoreCase(providerType);
        validateOutboundUrl(rawUrl, allowLocalOllama, false);
    }

    public static void validateMcpEndpoint(String rawUrl) {
        validateOutboundUrl(rawUrl, false, true);
    }

    public static void validateOutboundUrl(String rawUrl, boolean allowLocalOllama, boolean allowBuiltinMcp) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new UnsafeUrlException("目标 URL 不能为空");
        }
        URI uri;
        try {
            uri = URI.create(rawUrl.trim());
        } catch (Exception e) {
            throw new UnsafeUrlException("URL 格式非法，请输入合法的 http 或 https 地址", e);
        }

        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new UnsafeUrlException("仅允许 http / https 协议");
        }
        if (uri.getUserInfo() != null && !uri.getUserInfo().isBlank()) {
            throw new UnsafeUrlException("禁止在 URL 中内嵌认证凭据");
        }

        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new UnsafeUrlException("URL 缺少合法主机名");
        }
        String lowerHost = host.toLowerCase(Locale.ROOT);
        if (lowerHost.startsWith("[") && lowerHost.endsWith("]")) {
            lowerHost = lowerHost.substring(1, lowerHost.length() - 1);
        }

        if (BLOCKED_HOSTNAMES.contains(lowerHost) || lowerHost.endsWith(".internal") && !"host.docker.internal".equals(lowerHost)) {
            throw new UnsafeUrlException("目标地址属于受限或内部基础设施域名，禁止访问");
        }

        // Narrow exemption 1: Platform built-in loopback MCP server
        String path = uri.getPath() == null ? "" : uri.getPath();
        if (allowBuiltinMcp
                && isLoopbackLiteral(lowerHost)
                && "/api/mcp-builtin/rpc".equals(path)) {
            return;
        }

        // Narrow exemption 2: Local Ollama server (explicit OLLAMA provider on loopback / host.docker.internal)
        if (allowLocalOllama
                && (isLoopbackLiteral(lowerHost) || "host.docker.internal".equals(lowerHost))) {
            int port = uri.getPort();
            if (port == 11434 || port == -1) {
                return;
            }
            throw new UnsafeUrlException("本地 Ollama 仅允许访问默认端口 11434");
        }

        if ("host.docker.internal".equals(lowerHost) || "localhost".equals(lowerHost)
                || lowerHost.equals("invalid") || lowerHost.endsWith(".invalid")
                || lowerHost.endsWith(".localhost")) {
            // RFC 2606 / RFC 6761 reserved names never identify a public model/MCP service; reject
            // explicitly so a wildcard/fake-IP local resolver cannot map them onto a non-blocked IP.
            throw new UnsafeUrlException("目标主机名为保留域名，禁止访问");
        }

        // Resolve DNS and inspect all returned IP addresses to defend against private IP & cloud IMDS access.
        // Fail-closed: a hostname that cannot be resolved and is not a valid IP literal must be rejected.
        try {
            InetAddress[] addresses = resolveAndValidate(lowerHost);
            for (InetAddress addr : addresses) {
                if (isForbiddenAddress(addr)) {
                    throw new UnsafeUrlException("检测到内网 / 回环 / 元数据 IP 地址，已拦截 SSRF 请求");
                }
            }
        } catch (UnsafeUrlException iae) {
            throw iae;
        } catch (IllegalArgumentException iae) {
            throw new UnsafeUrlException("目标地址属于受限网段，禁止访问", iae);
        } catch (UnknownHostException e) {
            throw new UnsafeUrlException("目标主机名无法解析，请检查域名是否正确", e);
        } catch (Exception e) {
            throw new UnsafeUrlException("目标地址校验失败，已按安全策略拒绝", e);
        }
    }

    /**
     * Resolves a host and checks every resolved address against the private/loopback blocklist.
     * Exposed so a caller that can pin the resolved IP at connection time can mitigate DNS rebinding.
     *
     * @throws UnknownHostException if the host cannot be resolved
     * @throws IllegalArgumentException if the host is a forbidden IP literal (message never echoes host)
     */
    public static InetAddress[] resolveAndValidate(String host) throws UnknownHostException {
        // 1. Recognize a numeric IP literal (dotted decimal, decimal integer, hex, octal) without DNS.
        byte[] literal = parseNumericIpv4(host);
        if (literal != null) {
            InetAddress addr = InetAddress.getByAddress(literal);
            if (isForbiddenAddress(addr)) {
                throw new UnsafeUrlException("检测到内网 / 回环 / 元数据 IP 地址，已拦截 SSRF 请求");
            }
            return new InetAddress[]{addr};
        }
        InetAddress[] addresses = InetAddress.getAllByName(host);
        for (InetAddress addr : addresses) {
            if (isForbiddenAddress(addr)) {
                throw new UnsafeUrlException("检测到内网 / 回环 / 元数据 IP 地址，已拦截 SSRF 请求");
            }
        }
        return addresses;
    }

    static boolean isForbiddenAddress(InetAddress addr) {
        if (addr.isAnyLocalAddress()
                || addr.isLoopbackAddress()
                || addr.isLinkLocalAddress()
                || addr.isSiteLocalAddress()
                || addr.isMulticastAddress()) {
            return true;
        }
        byte[] bytes = addr.getAddress();
        if (bytes.length == 4) {
            return isForbiddenIpv4(bytes);
        }
        if (bytes.length == 16) {
            // Strip IPv4-mapped (::ffff:a.b.c.d) and IPv4-compatible (::a.b.c.d) forms and re-check as IPv4.
            byte[] mappedV4 = extractEmbeddedIpv4(bytes);
            if (mappedV4 != null) {
                return isForbiddenIpv4(mappedV4);
            }
            int b0 = bytes[0] & 0xFF;
            // fc00::/7 Unique Local IPv6 (ULA)
            if ((b0 & 0xFE) == 0xFC) return true;
            // fe80::/10 link-local
            if (b0 == 0xFE && (bytes[1] & 0xC0) == 0x80) return true;
            // ff00::/8 multicast
            if (b0 == 0xFF) return true;
        }
        return false;
    }

    private static boolean isForbiddenIpv4(byte[] b) {
        int b0 = b[0] & 0xFF;
        int b1 = b[1] & 0xFF;
        // 0.0.0.0/8 ("this network")
        if (b0 == 0) return true;
        // 127.0.0.0/8 loopback
        if (b0 == 127) return true;
        // 10.0.0.0/8 private
        if (b0 == 10) return true;
        // 172.16.0.0/12 private
        if (b0 == 172 && b1 >= 16 && b1 <= 31) return true;
        // 192.168.0.0/16 private
        if (b0 == 192 && b1 == 168) return true;
        // 169.254.0.0/16 link-local / cloud IMDS
        if (b0 == 169 && b1 == 254) return true;
        // 100.64.0.0/10 (Carrier-Grade NAT & Aliyun ECS Metadata 100.100.100.200)
        if (b0 == 100 && b1 >= 64 && b1 <= 127) return true;
        // 224.0.0.0/4 multicast
        if (b0 >= 224) return true;
        return false;
    }

    /**
     * Extracts the embedded IPv4 address from an IPv6 byte array when the address is an
     * IPv4-mapped address (`::ffff:a.b.c.d`) or an IPv4-compatible address (`::a.b.c.d`).
     * Returns {@code null} otherwise.
     */
    private static byte[] extractEmbeddedIpv4(byte[] v6) {
        boolean mapped = true;
        boolean compatible = true;
        for (int i = 0; i < 10; i++) {
            if (v6[i] != 0) {
                mapped = false;
                compatible = false;
                break;
            }
        }
        if (mapped && v6[10] == (byte) 0xFF && v6[11] == (byte) 0xFF) {
            return new byte[]{v6[12], v6[13], v6[14], v6[15]};
        }
        if (compatible && v6[10] == 0 && v6[11] == 0) {
            return new byte[]{v6[12], v6[13], v6[14], v6[15]};
        }
        return null;
    }

    /**
     * Recognizes a non-dotted IPv4 literal: decimal integer (`2130706433`),
     * hexadecimal (`0x7f000001`) or octal (`017700000001`). Returns the 4 address bytes,
     * or {@code null} if the host is not such a literal.
     */
    static byte[] parseNumericIpv4(String host) {
        String h = host == null ? "" : host.trim();
        if (h.isEmpty() || h.contains(".") || h.contains(":")) {
            return null;
        }
        long value;
        try {
            if (h.startsWith("0x") || h.startsWith("0X")) {
                value = Long.parseLong(h.substring(2), 16);
            } else if (h.length() > 1 && h.charAt(0) == '0') {
                value = Long.parseLong(h, 8);
            } else {
                value = Long.parseLong(h, 10);
            }
        } catch (NumberFormatException e) {
            return null;
        }
        if (value < 0 || value > 0xffffffffL) {
            return null;
        }
        return new byte[]{
                (byte) (value >>> 24), (byte) (value >>> 16),
                (byte) (value >>> 8), (byte) value
        };
    }

    private static boolean isLoopbackLiteral(String host) {
        if ("127.0.0.1".equals(host) || "localhost".equals(host)) {
            return true;
        }
        byte[] literal = parseNumericIpv4(host);
        if (literal != null) {
            return literal[0] == 127;
        }
        try {
            InetAddress addr = InetAddress.getByName(host);
            return addr.isLoopbackAddress();
        } catch (UnknownHostException e) {
            return false;
        }
    }
}
