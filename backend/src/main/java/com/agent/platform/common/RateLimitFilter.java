package com.agent.platform.common;

import com.agent.platform.security.AuthUser;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Route-Tiered Atomic Redis Lua ZSET Sliding-Window Rate Limiter:
 *   - `auth` tier (`/api/auth/login`, `/api/auth/register`): IP-scoped brute-force & spam guard (default 10/min)
 *   - `eval` tier (`/api/eval/datasets/{id}/run`): user-scoped Embedding/Rerank billing-burst guard (default 6/min)
 *   - `chat` tier (`/api/chat/**`): user/IP-scoped streaming chat guard (default 30/min)
 *   - `checkpoint` tier (`POST /api/checkpoints/{key}/resume`): user-scoped resume guard (default 30/min)
 *
 * Eliminates fixed-window boundary burst & INCR/EXPIRE crash race via a single atomic Lua RTT,
 * emits standard `X-RateLimit-*` / `Retry-After` headers.
 *
 * Client IP resolution only honors `X-Forwarded-For` when the direct peer belongs to a configured
 * trusted proxy network; otherwise the spoofable header is ignored. When Redis is unreachable,
 * a bounded in-memory sliding window keeps the auth/eval/chat tiers protected instead of opening
 * the floodgate.
 */
@Slf4j
@Component
public class RateLimitFilter extends OncePerRequestFilter {

    private static final long WINDOW_MS = 60_000L;
    private static final int MAX_LOCAL_KEYS = 2_000;

    /**
     * Atomic ZSET sliding-window script:
     *   KEYS[1] = rate limit key
     *   ARGV[1] = current epoch ms
     *   ARGV[2] = window size ms (60000)
     *   ARGV[3] = max requests per window
     *   ARGV[4] = unique request member id
     * Returns remaining quota (>= 0) when allowed, or -1 when rate-limited.
     */
    private static final DefaultRedisScript<Long> SLIDING_WINDOW_SCRIPT;

    static {
        SLIDING_WINDOW_SCRIPT = new DefaultRedisScript<>();
        SLIDING_WINDOW_SCRIPT.setResultType(Long.class);
        SLIDING_WINDOW_SCRIPT.setScriptText("""
                local key = KEYS[1]
                local now = tonumber(ARGV[1])
                local window = tonumber(ARGV[2])
                local limit = tonumber(ARGV[3])
                local member = ARGV[4]

                redis.call('ZREMRANGEBYSCORE', key, '-inf', now - window)
                local current = redis.call('ZCARD', key)
                if current >= limit then
                    return -1
                end
                redis.call('ZADD', key, now, member)
                redis.call('PEXPIRE', key, window + 5000)
                return limit - current - 1
                """);
    }

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    @Value("${app.security.rate-limit-chat-per-minute:30}")
    private int chatLimitPerMinute = 30;

    @Value("${app.security.rate-limit-auth-per-minute:10}")
    private int authLimitPerMinute = 10;

    @Value("${app.security.rate-limit-eval-per-minute:6}")
    private int evalLimitPerMinute = 6;

    @Value("${app.security.rate-limit-local-fallback-enabled:true}")
    private boolean localFallbackEnabled = true;

    /**
     * Comma-separated trusted proxy IPs / CIDRs. XFF is honored only when the direct peer
     * matches one of these; otherwise the header is treated as untrusted and ignored.
     */
    @Value("${app.security.trusted-proxies:127.0.0.1,0:0:0:0:0:0:0:1,::1,10.0.0.0/8,172.16.0.0/12,192.168.0.0/16}")
    private String trustedProxies = "127.0.0.1,0:0:0:0:0:0:0:1,::1,10.0.0.0/8,172.16.0.0/12,192.168.0.0/16";

    private final List<TrustedProxyEntry> trustedProxyEntries = new ArrayList<>();

    /** Bounded in-memory fallback sliding window used only when Redis is unavailable. */
    private final ConcurrentHashMap<String, List<Long>> localBuckets = new ConcurrentHashMap<>();

    public RateLimitFilter(StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
    }

    @jakarta.annotation.PostConstruct
    void initTrustedProxies() {
        trustedProxyEntries.clear();
        if (trustedProxies == null || trustedProxies.isBlank()) {
            return;
        }
        for (String entry : trustedProxies.split(",")) {
            String trimmed = entry.trim();
            if (trimmed.isEmpty()) continue;
            try {
                trustedProxyEntries.add(TrustedProxyEntry.parse(trimmed));
            } catch (UnknownHostException e) {
                log.warn("Skipping unparseable trusted proxy entry: {} ({})", trimmed, e.getMessage());
            }
        }
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return resolveRule(request) == null;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        RateRule rule = resolveRule(request);
        if (rule == null) {
            filterChain.doFilter(request, response);
            return;
        }
        String subject = rule.ipOnly ? resolveClientIp(request) : resolveSubject(request);
        String key = "agent:rl:" + rule.tier + ":sw:" + subject;
        long nowMs = System.currentTimeMillis();
        // Full UUID guarantees the ZSET member is unique even for same-millisecond concurrent requests,
        // so duplicate-member ZADD cannot collapse the count.
        String member = nowMs + "-" + UUID.randomUUID();

        boolean allowed;
        try {
            Long remaining = redisTemplate.execute(
                    SLIDING_WINDOW_SCRIPT,
                    Collections.singletonList(key),
                    String.valueOf(nowMs),
                    String.valueOf(WINDOW_MS),
                    String.valueOf(rule.limitPerMinute),
                    member
            );
            response.setHeader("X-RateLimit-Policy", rule.tier + ";" + rule.limitPerMinute + ";w=60");
            response.setHeader("X-RateLimit-Limit", String.valueOf(rule.limitPerMinute));
            if (remaining != null && remaining < 0) {
                response.setHeader("X-RateLimit-Remaining", "0");
                response.setHeader("Retry-After", "60");
                response.setStatus(429);
                response.setContentType(MediaType.APPLICATION_JSON_VALUE);
                response.setCharacterEncoding("UTF-8");
                response.getWriter().write(objectMapper.writeValueAsString(
                        Result.fail(ErrorCode.TOO_MANY_REQUESTS,
                                rule.label + "请求过于频繁（滑动窗口限制 " + rule.limitPerMinute + " 次/分钟），请稍后再试")));
                return;
            }
            if (remaining != null) {
                response.setHeader("X-RateLimit-Remaining", String.valueOf(remaining));
            }
            allowed = true;
        } catch (Exception e) {
            log.warn("Redis sliding-window rate limit unavailable [tier={}], switching to local fallback: {}",
                    rule.tier, e.getMessage());
            allowed = localFallbackEnabled && localAllow(key, rule.limitPerMinute, nowMs);
        }

        if (!allowed) {
            response.setHeader("X-RateLimit-Policy", rule.tier + ";" + rule.limitPerMinute + ";w=60");
            response.setHeader("X-RateLimit-Limit", String.valueOf(rule.limitPerMinute));
            response.setHeader("X-RateLimit-Remaining", "0");
            response.setHeader("Retry-After", "60");
            response.setStatus(429);
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.setCharacterEncoding("UTF-8");
            response.getWriter().write(objectMapper.writeValueAsString(
                    Result.fail(ErrorCode.TOO_MANY_REQUESTS,
                            rule.label + "请求过于频繁（滑动窗口限制 " + rule.limitPerMinute + " 次/分钟），请稍后再试")));
            return;
        }
        filterChain.doFilter(request, response);
    }

    private RateRule resolveRule(HttpServletRequest request) {
        String uri = request.getRequestURI();
        if (uri == null) return null;
        if (uri.startsWith("/api/chat/")) {
            return new RateRule("chat", "对话", chatLimitPerMinute, false);
        }
        if ("POST".equalsIgnoreCase(request.getMethod())
                && ("/api/auth/login".equals(uri) || "/api/auth/register".equals(uri))) {
            return new RateRule("auth", "认证", authLimitPerMinute, true);
        }
        if ("POST".equalsIgnoreCase(request.getMethod())
                && uri.startsWith("/api/eval/datasets/") && uri.endsWith("/run")) {
            return new RateRule("eval", "评测任务", evalLimitPerMinute, false);
        }
        if ("POST".equalsIgnoreCase(request.getMethod())
                && uri.startsWith("/api/checkpoints/") && uri.endsWith("/resume")) {
            return new RateRule("checkpoint", "检查点恢复", chatLimitPerMinute, false);
        }
        return null;
    }

    private String resolveSubject(HttpServletRequest request) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof AuthUser u) {
            return "u" + u.getUserId();
        }
        return resolveClientIp(request);
    }

    /**
     * Resolves the client IP. The `X-Forwarded-For` header is only consulted when the direct
     * peer is a configured trusted proxy; the client address is the rightmost XFF segment that
     * is itself not a trusted proxy. Non-IP strings in the header are rejected as bucket keys.
     */
    private String resolveClientIp(HttpServletRequest request) {
        String remoteAddr = request.getRemoteAddr();
        if (isTrustedProxy(remoteAddr)) {
            String xff = request.getHeader("X-Forwarded-For");
            if (xff != null && !xff.isBlank()) {
                String[] chain = xff.split(",");
                for (int i = chain.length - 1; i >= 0; i--) {
                    String candidate = chain[i].trim();
                    if (candidate.isEmpty() || !isIpLiteral(candidate)) continue;
                    if (!isTrustedProxy(candidate)) {
                        return candidate;
                    }
                }
            }
        }
        return remoteAddr;
    }

    private boolean isTrustedProxy(String ip) {
        if (ip == null || ip.isBlank()) return false;
        try {
            InetAddress addr = InetAddress.getByName(ip);
            for (TrustedProxyEntry entry : trustedProxyEntries) {
                if (entry.matches(addr)) return true;
            }
        } catch (UnknownHostException ignored) {
            // Not an IP literal -> never a trusted proxy
        }
        return false;
    }

    private static boolean isIpLiteral(String value) {
        if (value == null || value.isBlank()) return false;
        String trimmed = value.trim();
        if (trimmed.contains(":")) {
            // Real IPv6 literal: the JVM parses numeric literals without DNS lookup; a malformed
            // token (e.g. "evil:garbage") fails UnknownHostException and must NOT become a bucket key.
            try {
                InetAddress.getByName(trimmed);
                return true;
            } catch (UnknownHostException e) {
                return false;
            }
        }
        if (trimmed.contains(".")) {
            String[] parts = trimmed.split("\\.");
            if (parts.length != 4) return false;
            for (String p : parts) {
                try {
                    int n = Integer.parseInt(p);
                    if (n < 0 || n > 255) return false;
                } catch (NumberFormatException e) {
                    return false;
                }
            }
            return true;
        }
        return SafeUrlValidator.parseNumericIpv4(trimmed) != null;
    }

    /**
     * Bounded in-memory sliding window. Rejects when the key already has `limit` hits in the
     * current window; expired timestamps are pruned on each access. The map is capped to avoid
     * memory exhaustion under an attack; when still over capacity after pruning expired buckets,
     * the oldest active buckets are evicted by earliest hit timestamp — active counters are
     * never wiped as a whole-table reset.
     */
    private boolean localAllow(String key, int limit, long nowMs) {
        List<Long> hits = localBuckets.computeIfAbsent(key, k -> new ArrayList<>());
        synchronized (hits) {
            hits.removeIf(t -> nowMs - t > WINDOW_MS);
            if (hits.size() >= limit) {
                return false;
            }
            hits.add(nowMs);
        }
        if (localBuckets.size() > MAX_LOCAL_KEYS) {
            purgeLocalBuckets(nowMs);
        }
        return true;
    }

    private void purgeLocalBuckets(long nowMs) {
        localBuckets.entrySet().removeIf(entry -> {
            synchronized (entry.getValue()) {
                entry.getValue().removeIf(t -> nowMs - t > WINDOW_MS);
                return entry.getValue().isEmpty();
            }
        });
        if (localBuckets.size() > MAX_LOCAL_KEYS) {
            int excess = localBuckets.size() - MAX_LOCAL_KEYS;
            // Evict the oldest active buckets (by earliest hit in window) instead of resetting
            // every counter; hot keys still inside their window are preserved.
            List<Map.Entry<String, Long>> oldest = localBuckets.entrySet().stream()
                    .map(entry -> Map.entry(entry.getKey(), earliestHit(entry.getValue())))
                    .filter(entry -> entry.getValue() != null)
                    .sorted(Comparator.comparingLong(Map.Entry::getValue))
                    .limit(excess)
                    .toList();
            for (Map.Entry<String, Long> entry : oldest) {
                List<Long> bucket = localBuckets.get(entry.getKey());
                if (bucket != null) {
                    synchronized (bucket) {
                        bucket.clear();
                    }
                }
            }
            localBuckets.entrySet().removeIf(entry -> entry.getValue().isEmpty());
            log.warn("Local rate-limit fallback bucket map exceeded {} keys; evicted {} oldest active buckets",
                    MAX_LOCAL_KEYS, excess);
        }
    }

    private static Long earliestHit(List<Long> hits) {
        synchronized (hits) {
            return hits.isEmpty() ? null : hits.get(0);
        }
    }

    private record RateRule(String tier, String label, int limitPerMinute, boolean ipOnly) {
    }

    /**
     * A trusted proxy entry: either an exact IP or a CIDR block (`10.0.0.0/8`).
     */
    private record TrustedProxyEntry(InetAddress address, int prefixBits) {

        static TrustedProxyEntry parse(String raw) throws UnknownHostException {
            int slash = raw.indexOf('/');
            if (slash < 0) {
                return new TrustedProxyEntry(InetAddress.getByName(raw), -1);
            }
            String ip = raw.substring(0, slash).trim();
            int prefix = Integer.parseInt(raw.substring(slash + 1).trim());
            return new TrustedProxyEntry(InetAddress.getByName(ip), prefix);
        }

        boolean matches(InetAddress other) {
            if (prefixBits < 0) {
                return address.equals(other);
            }
            byte[] a = address.getAddress();
            byte[] b = other.getAddress();
            if (a.length != b.length) return false;
            int fullBytes = prefixBits / 8;
            for (int i = 0; i < fullBytes; i++) {
                if (a[i] != b[i]) return false;
            }
            int remainingBits = prefixBits % 8;
            if (remainingBits > 0) {
                int mask = (0xFF << (8 - remainingBits)) & 0xFF;
                return (a[fullBytes] & mask) == (b[fullBytes] & mask);
            }
            return true;
        }
    }
}
