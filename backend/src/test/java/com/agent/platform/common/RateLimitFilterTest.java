package com.agent.platform.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.Collections;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RateLimitFilterTest {

    @SuppressWarnings("unchecked")
    @Test
    void allowsChatRequestAndEmitsRateLimitPolicyHeaders() throws Exception {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any(), any())).thenReturn(29L);

        RateLimitFilter filter = new RateLimitFilter(redis, new ObjectMapper());
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/chat/stream");
        req.setRemoteAddr("10.0.0.1");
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

        RateLimitFilter filter = new RateLimitFilter(redis, new ObjectMapper());
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/auth/login");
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
        when(redis.execute(any(RedisScript.class), anyList(), any(), eq("60000"), eq("6"), any())).thenReturn(-1L);

        RateLimitFilter filter = new RateLimitFilter(redis, new ObjectMapper());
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
    void failsOpenWhenRedisThrowsException() throws Exception {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any(), any()))
                .thenThrow(new RuntimeException("Redis connection refused"));

        RateLimitFilter filter = new RateLimitFilter(redis, new ObjectMapper());
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/chat/stream");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(req, resp, chain);

        verify(chain, times(1)).doFilter(req, resp);
    }

    @Test
    void skipsUnprotectedReadEndpoints() throws Exception {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        RateLimitFilter filter = new RateLimitFilter(redis, new ObjectMapper());
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/health");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(req, resp, chain);

        verifyNoInteractions(redis);
        verify(chain, times(1)).doFilter(req, resp);
    }
}
