package com.agent.platform.config;

import com.agent.platform.common.RateLimitFilter;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Hardening regression: the Redis-down local fallback must never wipe active counters as a
 * whole-table reset when the 2000-key cap is exceeded; and POST /api/checkpoints/{key}/resume
 * must be covered by the checkpoint tier.
 */
class RateLimitFilterHardeningTest {

    private StringRedisTemplate redis;

    @BeforeEach
    void setUp() {
        redis = mock(StringRedisTemplate.class);
    }

    private RateLimitFilter newFallbackFilter() {
        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any(), any()))
                .thenThrow(new RuntimeException("Redis connection refused"));
        RateLimitFilter filter = new RateLimitFilter(redis, new ObjectMapper());
        ReflectionTestUtils.invokeMethod(filter, "initTrustedProxies");
        ReflectionTestUtils.setField(filter, "authLimitPerMinute", 2);
        return filter;
    }

    @Test
    void hotKeyCounterSurvivesOverflowPurge() throws Exception {
        RateLimitFilter filter = newFallbackFilter();

        // Flood 2001 distinct forged IPs to exceed the 2000-key local fallback cap.
        for (int i = 0; i < 2001; i++) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/auth/login");
            req.setRemoteAddr("198.51.100." + (i % 250) + "." + (i / 250));
            MockHttpServletResponse resp = new MockHttpServletResponse();
            FilterChain chain = mock(FilterChain.class);
            filter.doFilter(req, resp, chain);
        }

        // Hot key: first two requests fit the limit, the third must still be blocked —
        // its counter was not reset by the overflow purge.
        for (int i = 0; i < 2; i++) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/auth/login");
            req.setRemoteAddr("203.0.113.100");
            MockHttpServletResponse resp = new MockHttpServletResponse();
            FilterChain chain = mock(FilterChain.class);
            filter.doFilter(req, resp, chain);
            assertEquals(200, resp.getStatus(), "hot request " + i + " should be allowed");
            verify(chain, times(1)).doFilter(req, resp);
        }

        MockHttpServletRequest blocked = new MockHttpServletRequest("POST", "/api/auth/login");
        blocked.setRemoteAddr("203.0.113.100");
        MockHttpServletResponse blockedResp = new MockHttpServletResponse();
        FilterChain blockedChain = mock(FilterChain.class);
        filter.doFilter(blocked, blockedResp, blockedChain);
        assertEquals(429, blockedResp.getStatus());
        verify(blockedChain, never()).doFilter(any(), any());
    }

    @Test
    void checkpointResumeIsRateLimited() throws Exception {
        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any(), any()))
                .thenReturn(29L);
        RateLimitFilter filter = new RateLimitFilter(redis, new ObjectMapper());
        ReflectionTestUtils.invokeMethod(filter, "initTrustedProxies");

        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/checkpoints/chk_1/resume");
        req.setRemoteAddr("203.0.113.200");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);
        filter.doFilter(req, resp, chain);

        assertEquals(200, resp.getStatus());
        assertEquals("checkpoint;30;w=60", resp.getHeader("X-RateLimit-Policy"));

        @SuppressWarnings("unchecked")
        org.mockito.ArgumentCaptor<List<String>> keysCaptor =
                org.mockito.ArgumentCaptor.forClass(List.class);
        verify(redis).execute(any(RedisScript.class), keysCaptor.capture(),
                any(), eq("60000"), eq("30"), any());
        assertEquals("agent:rl:checkpoint:sw:203.0.113.200", keysCaptor.getValue().get(0));
        verify(chain, times(1)).doFilter(req, resp);
    }

    @Test
    void checkpointListAndGetAreNotFiltered() throws Exception {
        RateLimitFilter filter = newFallbackFilter();

        MockHttpServletRequest getOne = new MockHttpServletRequest("GET", "/api/checkpoints/chk_1");
        getOne.setRemoteAddr("203.0.113.201");
        MockHttpServletResponse getOneResp = new MockHttpServletResponse();
        FilterChain getOneChain = mock(FilterChain.class);
        filter.doFilter(getOne, getOneResp, getOneChain);
        verify(getOneChain, times(1)).doFilter(any(), any());

        MockHttpServletRequest list = new MockHttpServletRequest("GET", "/api/checkpoints");
        list.setRemoteAddr("203.0.113.202");
        MockHttpServletResponse listResp = new MockHttpServletResponse();
        FilterChain listChain = mock(FilterChain.class);
        filter.doFilter(list, listResp, listChain);
        verify(listChain, times(1)).doFilter(any(), any());

        verifyNoInteractions(redis);
    }
}
