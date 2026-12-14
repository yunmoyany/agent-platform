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
 * Atomic Redis Lua ZSET Sliding-Window Rate Limiter for chat streaming endpoints.
 *   - Eliminates fixed-window boundary burst & INCR/EXPIRE crash race via a single atomic Lua RTT
 *   - Emits standard X-RateLimit-Limit / X-RateLimit-Remaining / Retry-After headers
 *   - Fails open if Redis is temporarily unreachable so core availability is preserved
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

    public RateLimitFilter(StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String uri = request.getRequestURI();
        return uri == null || !uri.startsWith("/api/chat/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String subject = resolveSubject(request);
        String key = "agent:rl:chat:sw:" + subject;
        long nowMs = System.currentTimeMillis();
        String member = nowMs + "-" + UUID.randomUUID().toString().substring(0, 8);

        try {
            Long remaining = redisTemplate.execute(
                    SLIDING_WINDOW_SCRIPT,
                    Collections.singletonList(key),
                    String.valueOf(nowMs),
                    String.valueOf(WINDOW_MS),
                    String.valueOf(chatLimitPerMinute),
                    member
            );
            response.setHeader("X-RateLimit-Limit", String.valueOf(chatLimitPerMinute));
            if (remaining != null && remaining < 0) {
                response.setHeader("X-RateLimit-Remaining", "0");
                response.setHeader("Retry-After", "60");
                response.setStatus(429);
                response.setContentType(MediaType.APPLICATION_JSON_VALUE);
                response.setCharacterEncoding("UTF-8");
                response.getWriter().write(objectMapper.writeValueAsString(
                        Result.fail(ErrorCode.TOO_MANY_REQUESTS,
                                "对话请求过于频繁（滑动窗口限制 " + chatLimitPerMinute + " 次/分钟），请稍后再试")));
                return;
            }
            if (remaining != null) {
                response.setHeader("X-RateLimit-Remaining", String.valueOf(remaining));
            }
        } catch (Exception e) {
            log.warn("Redis sliding-window rate limit skipped (fail-open): {}", e.getMessage());
        }
        filterChain.doFilter(request, response);
    }

    private String resolveSubject(HttpServletRequest request) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof AuthUser u) {
            return "u" + u.getUserId();
        }
        String ip = request.getHeader("X-Forwarded-For");
        if (ip != null && !ip.isBlank()) {
            return ip.split(",")[0].trim();
        }
        return request.getRemoteAddr();
    }
}
