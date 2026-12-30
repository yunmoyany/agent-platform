package com.agent.platform.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Collections;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RateLimitFilterTest {

    private RateLimitFilter newFilter(StringRedisTemplate redis) {
        RateLimitFilter filter = new RateLimitFilter(redis, new ObjectMapper());
        filter.initTrustedProxies();
        return filter;
    }

    @SuppressWarnings("unchecked")
    @Test
    void allowsChatRequestAndEmitsRateLimitPolicyHeaders() throws Exception {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any(), any())).thenReturn(29L);

        RateLimitFilter filter = newFilter(redis);
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/chat/stream");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(req, resp, chain);

        assertEquals(200, resp.getStatus());
        assertEquals("chat;30;w=60", resp.getHeader("X-RateLimit-Policy"));
        assertEquals("30", resp.getHeader("X-RateLimit-Limit"));
        assertEquals("29", resp.getHeader("X-RateLimit-Remaining"));
        verify(chain, times(1)).doFilter(req, resp);
    }

    @SuppressWarnings("unchecked")
    @Test
    void blocksAuthBruteForceWithStricter10PerMinIpTier() throws Exception {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.execute(any(RedisScript.class), eq(Collections.singletonList("agent:rl:auth:sw:203.0.113.9")),
                any(), eq("60000"), eq("10"), any())).thenReturn(-1L);

        RateLimitFilter filter = newFilter(redis);
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/auth/login");
        req.setRemoteAddr("127.0.0.1"); // trusted proxy loopback
        req.addHeader("X-Forwarded-For", "203.0.113.9, 10.0.0.1");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(req, resp, chain);

        assertEquals(429, resp.getStatus());
        assertEquals("auth;10;w=60", resp.getHeader("X-RateLimit-Policy"));
        assertEquals("0", resp.getHeader("X-RateLimit-Remaining"));
        assertEquals("60", resp.getHeader("Retry-After"));
        assertTrue(resp.getContentAsString().contains("认证请求过于频繁"));
        verify(chain, never()).doFilter(any(), any());
    }

    @SuppressWarnings("unchecked")
    @Test
    void blocksEvalRunBurstWith6PerMinTier() throws Exception {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), eq("6"), any())).thenReturn(-1L);

        RateLimitFilter filter = newFilter(redis);
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/eval/datasets/1/run");
        req.setRemoteAddr("10.0.0.5");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(req, resp, chain);

        assertEquals(429, resp.getStatus());
        assertEquals("eval;6;w=60", resp.getHeader("X-RateLimit-Policy"));
        verify(chain, never()).doFilter(any(), any());
    }

    @SuppressWarnings("unchecked")
    @Test
    void localFallbackKeepsAuthTierBoundedWhenRedisDown() throws Exception {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any(), any()))
                .thenThrow(new RuntimeException("Redis connection refused"));

        RateLimitFilter filter = newFilter(redis);
        ReflectionTestUtils.setField(filter, "authLimitPerMinute", 2);

        // First two requests fit the local fallback window and are allowed.
        for (int i = 0; i < 2; i++) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/auth/login");
            MockHttpServletResponse resp = new MockHttpServletResponse();
            FilterChain chain = mock(FilterChain.class);
            filter.doFilter(req, resp, chain);
            assertEquals(200, resp.getStatus(), "request " + i + " should be allowed by fallback");
            verify(chain, times(1)).doFilter(req, resp);
        }

        // Third request exceeds the local fallback limit and is rejected.
        MockHttpServletRequest blocked = new MockHttpServletRequest("POST", "/api/auth/login");
        MockHttpServletResponse blockedResp = new MockHttpServletResponse();
        FilterChain blockedChain = mock(FilterChain.class);
        filter.doFilter(blocked, blockedResp, blockedChain);
        assertEquals(429, blockedResp.getStatus());
        verify(blockedChain, never()).doFilter(any(), any());
    }

    @SuppressWarnings("unchecked")
    @Test
    void ignoresForgedXffWhenDirectPeerIsUntrusted() throws Exception {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any(), any())).thenReturn(9L);

        RateLimitFilter filter = newFilter(redis);
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/auth/login");
        req.setRemoteAddr("203.0.113.5"); // public documentation range, not a trusted proxy
        req.addHeader("X-Forwarded-For", "203.0.113.9, 203.0.113.8");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(req, resp, chain);

        // Bucket key must use the real peer address, not the spoofed XFF value.
        verify(redis).execute(any(RedisScript.class),
                eq(Collections.singletonList("agent:rl:auth:sw:203.0.113.5")),
                any(), any(), any(), any());
        verify(chain, times(1)).doFilter(req, resp);
    }

    @SuppressWarnings("unchecked")
    @Test
    void trustedProxyChainResolvesRightmostNonTrustedClient() throws Exception {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.execute(any(RedisScript.class),
                eq(Collections.singletonList("agent:rl:auth:sw:203.0.113.9")),
                any(), any(), any(), any())).thenReturn(9L);

        RateLimitFilter filter = newFilter(redis);
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/auth/login");
        req.setRemoteAddr("172.16.0.2"); // inside 172.16.0.0/12 trusted proxy range
        // Chain: client 203.0.113.9 -> proxy 10.0.0.1 -> app
        req.addHeader("X-Forwarded-For", "203.0.113.9, 10.0.0.1");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(req, resp, chain);

        verify(redis).execute(any(RedisScript.class),
                eq(Collections.singletonList("agent:rl:auth:sw:203.0.113.9")),
                any(), any(), any(), any());
        verify(chain, times(1)).doFilter(req, resp);
    }
}
