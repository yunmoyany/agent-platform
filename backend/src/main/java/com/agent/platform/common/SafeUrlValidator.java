package com.agent.platform.common;

import java.net.InetAddress;
import java.net.URI;
import java.util.Locale;
import java.util.Set;

/**
 * SSRF (Server-Side Request Forgery) guardrail for user-configurable outbound endpoints
 * (Custom OpenAI-compatible Model Providers and External MCP Servers).
 *   1. Allows only `http` / `https` schemes with explicit hostnames (blocks `file://`, `gopher://`, etc.)
 *   2. Blocks Cloud Metadata endpoints (AWS/GCP 169.254.169.254, Aliyun 100.100.100.200)
 *   3. Blocks internal container/infrastructure hostnames (`mysql`, `redis`, `qdrant`, `metadata.google.internal`)
 *   4. Resolves hostnames and blocks loopback, private RFC-1918, link-local, multicast, and CGNAT (100.64.0.0/10) IPs,
 *      with explicit narrow exemptions ONLY for:
 *        - Built-in MCP ops endpoint (`/api/mcp-builtin/rpc` on loopback)
 *        - Local Ollama endpoints when providerType is explicitly `OLLAMA`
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
            throw new IllegalArgumentException("目标 URL 不能为空");
        }
        URI uri;
        try {
            uri = URI.create(rawUrl.trim());
        } catch (Exception e) {
            throw new IllegalArgumentException("URL 格式非法: " + e.getMessage());
        }

        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new IllegalArgumentException("仅允许 http / https 协议，已拦截: " + scheme);
        }
        if (uri.getUserInfo() != null && !uri.getUserInfo().isBlank()) {
            throw new IllegalArgumentException("禁止在 URL 中内嵌认证凭据");
        }

        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("URL 缺少合法主机名");
        }
        String lowerHost = host.toLowerCase(Locale.ROOT);
        if (lowerHost.startsWith("[") && lowerHost.endsWith("]")) {
            lowerHost = lowerHost.substring(1, lowerHost.length() - 1);
        }

        if (BLOCKED_HOSTNAMES.contains(lowerHost) || lowerHost.endsWith(".internal") && !"host.docker.internal".equals(lowerHost)) {
            throw new IllegalArgumentException("禁止访问内部基础设施或云元数据地址: " + host);
        }

        // Narrow exemption 1: Platform built-in loopback MCP server
        String path = uri.getPath() == null ? "" : uri.getPath();
        if (allowBuiltinMcp
                && ("127.0.0.1".equals(lowerHost) || "localhost".equals(lowerHost))
                && "/api/mcp-builtin/rpc".equals(path)) {
            return;
        }

        // Narrow exemption 2: Local Ollama server (explicit OLLAMA provider on loopback / host.docker.internal)
        if (allowLocalOllama
                && ("127.0.0.1".equals(lowerHost) || "localhost".equals(lowerHost) || "host.docker.internal".equals(lowerHost))) {
            int port = uri.getPort();
            if (port == 11434 || port == -1) {
                return;
            }
            throw new IllegalArgumentException("本地 Ollama 仅允许访问默认端口 11434，已拦截端口: " + port);
        }

        if ("host.docker.internal".equals(lowerHost) || "localhost".equals(lowerHost)) {
            throw new IllegalArgumentException("禁止访问本机或宿主机内网地址: " + host);
        }

        // Resolve DNS and inspect all returned IP addresses to defend against private IP & cloud IMDS access
        try {
            InetAddress[] addresses = InetAddress.getAllByName(lowerHost);
            for (InetAddress addr : addresses) {
                if (isForbiddenAddress(addr)) {
                    throw new IllegalArgumentException("检测到内网 / 回环 / 元数据 IP 地址，已拦截 SSRF 请求: " + host);
                }
            }
        } catch (IllegalArgumentException iae) {
            throw iae;
        } catch (Exception ignored) {
            // Unresolvable external hostnames (e.g. offline test environments): check literal IP patterns already done above
            if (looksLikePrivateIpv4Literal(lowerHost)) {
                throw new IllegalArgumentException("禁止访问私有网段 IP 地址: " + host);
            }
        }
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
            int b0 = bytes[0] & 0xFF;
            int b1 = bytes[1] & 0xFF;
            // 0.0.0.0/8 ("this network")
            if (b0 == 0) return true;
            // 100.64.0.0/10 (Carrier-Grade NAT & Aliyun ECS Metadata 100.100.100.200)
            if (b0 == 100 && (b1 >= 64 && b1 <= 127)) return true;
            // 169.254.0.0/16 (AWS/GCP/Azure IMDS)
            if (b0 == 169 && b1 == 254) return true;
        } else if (bytes.length == 16) {
            int b0 = bytes[0] & 0xFF;
            // fc00::/7 Unique Local IPv6 (ULA)
            if ((b0 & 0xFE) == 0xFC) return true;
        }
        return false;
    }

    private static boolean looksLikePrivateIpv4Literal(String host) {
        return host.startsWith("127.") || host.startsWith("10.")
                || host.startsWith("192.168.") || host.startsWith("169.254.")
                || host.startsWith("100.100.") || host.startsWith("0.");
    }
}
