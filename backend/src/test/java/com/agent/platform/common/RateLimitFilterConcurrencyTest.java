package com.agent.platform.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Concurrency and XFF-literal hardening regression for {@link RateLimitFilter}.
 *
 * <ul>
 *   <li>Redis-down local fallback: the check-and-increment must be atomic, so 200 concurrent
 *       requests against one key with a limit of 50 never over-release past the threshold;</li>
 *   <li>expired window buckets are pruned and the counter resets after the window elapses;</li>
 *   <li>behind a trusted proxy, malformed/garbage XFF segments are rejected as bucket keys, while
 *       real IPv4 / IPv6 literals are still honored (contract compatibility).</li>
 * </ul>
 */
class RateLimitFilterConcurrencyTest {

    private StringRedisTemplate redis;

    @BeforeEach
    void setUp() {
        redis = mock(StringRedisTemplate.class);
    }

    private RateLimitFilter newFallbackFilter(int authLimit) {
        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any(), any()))
                .thenThrow(new RuntimeException("Redis connection refused"));
        RateLimitFilter filter = new RateLimitFilter(redis, new ObjectMapper());
        ReflectionTestUtils.invokeMethod(filter, "initTrustedProxies");
        ReflectionTestUtils.setField(filter, "authLimitPerMinute", authLimit);
        return filter;
    }

    @Test
    void localFallbackIsAtomicUnderConcurrentLoad() throws Exception {
        int limit = 50;
        int threads = 200;
        RateLimitFilter filter = newFallbackFilter(limit);

        ExecutorService pool = Executors.newFixedThreadPool(16);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        ConcurrentLinkedQueue<Integer> statuses = new ConcurrentLinkedQueue<>();

        for (int i = 0; i < threads; i++) {
            pool.submit(() -> {
                try {
                    start.await();
                    MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/auth/login");
                    req.setRemoteAddr("203.0.113.50");
                    MockHttpServletResponse resp = new MockHttpServletResponse();
                    FilterChain chain = mock(FilterChain.class);
                    filter.doFilter(req, resp, chain);
                    statuses.add(resp.getStatus());
                } catch (Exception e) {
                    statuses.add(0);
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(10, TimeUnit.SECONDS));
        pool.shutdown();

        AtomicInteger allowed = new AtomicInteger();
        AtomicInteger blocked = new AtomicInteger();
        AtomicInteger other = new AtomicInteger();
        statuses.forEach(s -> {
            if (s == 200) allowed.incrementAndGet();
            else if (s == 429) blocked.incrementAndGet();
            else other.incrementAndGet();
        });
        assertEquals(0, other.get(), "no request should throw or return an unexpected status");
        assertEquals(threads, allowed.get() + blocked.get());
        assertEquals(limit, allowed.get(), "atomic window must release exactly the threshold count");
        assertTrue(blocked.get() >= threads - limit, "remaining requests must be rate-limited");
    }

    @Test
    void expiredBucketCounterResetsAfterWindow() {
        RateLimitFilter filter = newFallbackFilter(1);
        long nowMs = System.currentTimeMillis();
        String key = "agent:rl:auth:sw:expiry-key";

        Object first = ReflectionTestUtils.invokeMethod(filter, "localAllow", key, 1, nowMs - 61_000L);
        assertTrue((Boolean) first, "first hit in an expired window should be recorded");
        Object second = ReflectionTestUtils.invokeMethod(filter, "localAllow", key, 1, nowMs);
        assertTrue((Boolean) second, "expired hit must be pruned so the counter resets after the window");
    }

    @Test
    void garbageColonXffSegmentBehindTrustedProxyIsSkipped() throws Exception {
        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any(), any()))
                .thenReturn(9L);
        RateLimitFilter filter = new RateLimitFilter(redis, new ObjectMapper());
        ReflectionTestUtils.invokeMethod(filter, "initTrustedProxies");

        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/auth/login");
        req.setRemoteAddr("172.16.0.2"); // trusted proxy range
        req.addHeader("X-Forwarded-For", "evil:garbage, 203.0.113.9");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);
        filter.doFilter(req, resp, chain);

        @SuppressWarnings("unchecked")
        org.mockito.ArgumentCaptor<List<String>> keysCaptor =
                org.mockito.ArgumentCaptor.forClass(List.class);
        verify(redis).execute(any(RedisScript.class), keysCaptor.capture(),
                any(), eq("60000"), eq("10"), any());
        String key = keysCaptor.getValue().get(0);
        assertFalse(key.contains("evil:garbage"), "garbage XFF segment must not become a bucket key: " + key);
        assertEquals("agent:rl:auth:sw:203.0.113.9", key);
    }

    @Test
    void garbageOnlyXffFallsBackToPeerAddress() throws Exception {
        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any(), any()))
                .thenReturn(9L);
        RateLimitFilter filter = new RateLimitFilter(redis, new ObjectMapper());
        ReflectionTestUtils.invokeMethod(filter, "initTrustedProxies");

        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/auth/login");
        req.setRemoteAddr("172.16.0.2"); // trusted proxy range
        req.addHeader("X-Forwarded-For", "not-an-ip-at-all");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);
        filter.doFilter(req, resp, chain);

        @SuppressWarnings("unchecked")
        org.mockito.ArgumentCaptor<List<String>> keysCaptor =
                org.mockito.ArgumentCaptor.forClass(List.class);
        verify(redis).execute(any(RedisScript.class), keysCaptor.capture(),
                any(), eq("60000"), eq("10"), any());
        String key = keysCaptor.getValue().get(0);
        assertEquals("agent:rl:auth:sw:172.16.0.2", key, "unparseable XFF must fall back to peer address");
    }

    @Test
    void validIpv6XffBehindTrustedProxyIsStillHonored() throws Exception {
        when(redis.execute(any(RedisScript.class), eq(Collections.singletonList(
                "agent:rl:auth:sw:2001:db8::1")), any(), any(), any(), any())).thenReturn(9L);
        RateLimitFilter filter = new RateLimitFilter(redis, new ObjectMapper());
        ReflectionTestUtils.invokeMethod(filter, "initTrustedProxies");

        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/auth/login");
        req.setRemoteAddr("172.16.0.2"); // trusted proxy range
        req.addHeader("X-Forwarded-For", "2001:db8::1");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);
        filter.doFilter(req, resp, chain);

        verify(chain, org.mockito.Mockito.times(1)).doFilter(req, resp);
    }
}
