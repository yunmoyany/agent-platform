package com.agent.platform.security;

import io.jsonwebtoken.Claims;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

@Slf4j
@Component
public class JwtAuthFilter extends OncePerRequestFilter {

    public static final String BLACKLIST_PREFIX = "agent:jwt:blacklist:";

    private final JwtUtil jwtUtil;
    private final StringRedisTemplate redisTemplate;

    /**
     * When Redis is unavailable for the blacklist check, fail-open (allow the token) to avoid
     * taking the whole app offline on a Redis outage; set {@code false} to fail-closed.
     */
    @Value("${app.security.jwt-blacklist-fail-open:true}")
    private boolean blacklistFailOpen = true;

    private final AtomicLong blacklistLookupErrors = new AtomicLong();

    public JwtAuthFilter(JwtUtil jwtUtil, StringRedisTemplate redisTemplate) {
        this.jwtUtil = jwtUtil;
        this.redisTemplate = redisTemplate;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String token = extractToken(request);
        if (token != null) {
            try {
                Claims claims = jwtUtil.parseClaims(token);
                AuthUser user = jwtUtil.toAuthUser(claims);
                if (!isRevoked(user.getJti())) {
                    var authority = new SimpleGrantedAuthority("ROLE_" + (user.getRole() == null ? "USER" : user.getRole()));
                    var auth = new UsernamePasswordAuthenticationToken(user, token, List.of(authority));
                    SecurityContextHolder.getContext().setAuthentication(auth);
                }
            } catch (Exception e) {
                log.debug("Invalid JWT token: {}", e.getMessage());
            }
        }
        filterChain.doFilter(request, response);
    }

    private String extractToken(HttpServletRequest request) {
        String header = request.getHeader("Authorization");
        if (header != null && header.startsWith("Bearer ")) {
            return header.substring(7).trim();
        }
        return null;
    }

    private boolean isRevoked(String jti) {
        if (jti == null) return false;
        try {
            return Boolean.TRUE.equals(redisTemplate.hasKey(BLACKLIST_PREFIX + jti));
        } catch (Exception e) {
            long errors = blacklistLookupErrors.incrementAndGet();
            log.error("Redis unavailable for JWT blacklist check [failOpen={}, consecutiveErrors={}]: {}",
                    blacklistFailOpen, errors, e.getMessage());
            // Fail-open: assume token valid; fail-closed: treat as revoked and drop authentication.
            return !blacklistFailOpen;
        }
    }
}
