package com.agent.platform.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RateLimitFilterTest {

    @SuppressWarnings("unchecked")
    @Test
    void allowsRequestAndEmitsRateLimitHeadersWhenQuotaRemains() throws Exception {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any(), any())).thenReturn(29L);

        RateLimitFilter filter = new RateLimitFilter(redis, new ObjectMapper());
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/chat/stream");
        req.setRemoteAddr("10.0.0.1");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(req, resp, chain);

        assertEquals(200, resp.getStatus());
        assertEquals("30", resp.getHeader("X-RateLimit-Limit"));
        assertEquals("29", resp.getHeader("X-RateLimit-Remaining"));
        verify(chain, times(1)).doFilter(req, resp);
    }

    @SuppressWarnings("unchecked")
    @Test
    void blocksWith429AndRetryAfterWhenSlidingWindowExhausted() throws Exception {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any(), any())).thenReturn(-1L);

        RateLimitFilter filter = new RateLimitFilter(redis, new ObjectMapper());
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/chat/stream");
        req.setRemoteAddr("10.0.0.2");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(req, resp, chain);

        assertEquals(429, resp.getStatus());
        assertEquals("0", resp.getHeader("X-RateLimit-Remaining"));
        assertEquals("60", resp.getHeader("Retry-After"));
        assertTrue(resp.getContentAsString().contains("42900") || resp.getContentAsString().contains("滑动窗口"));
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
    void skipsNonChatEndpoints() throws Exception {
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
