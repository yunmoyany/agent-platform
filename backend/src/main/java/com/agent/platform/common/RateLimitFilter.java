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
import java.util.Collections;
import java.util.UUID;

/**
 * Route-Tiered Atomic Redis Lua ZSET Sliding-Window Rate Limiter:
 *   - `auth` tier (`/api/auth/login`, `/api/auth/register`): IP-scoped brute-force & spam guard (default 10/min)
 *   - `eval` tier (`/api/eval/datasets/{id}/run`): user-scoped Embedding/Rerank billing-burst guard (default 6/min)
 *   - `chat` tier (`/api/chat/**`): user/IP-scoped streaming chat guard (default 30/min)
 *
 * Eliminates fixed-window boundary burst & INCR/EXPIRE crash race via a single atomic Lua RTT,
 * emits standard `X-RateLimit-*` / `Retry-After` headers, and fails open if Redis is temporarily unreachable.
 */
@Slf4j
@Component
public class RateLimitFilter extends OncePerRequestFilter {

    private static final long WINDOW_MS = 60_000L;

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

    public RateLimitFilter(StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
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
        String member = nowMs + "-" + UUID.randomUUID().toString().substring(0, 8);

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
        } catch (Exception e) {
            log.warn("Redis sliding-window rate limit skipped [tier={}] (fail-open): {}", rule.tier, e.getMessage());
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
        return null;
    }

    private String resolveSubject(HttpServletRequest request) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof AuthUser u) {
            return "u" + u.getUserId();
        }
        return resolveClientIp(request);
    }

    private String resolveClientIp(HttpServletRequest request) {
        String ip = request.getHeader("X-Forwarded-For");
        if (ip != null && !ip.isBlank()) {
            return ip.split(",")[0].trim();
        }
        return request.getRemoteAddr();
    }

    private record RateRule(String tier, String label, int limitPerMinute, boolean ipOnly) {
    }
}
