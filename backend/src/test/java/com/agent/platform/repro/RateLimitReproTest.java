package com.agent.platform.repro;

import com.agent.platform.common.RateLimitFilter;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * 对抗性回归测试：限流过滤器（RateLimitFilter）的客户端识别契约。
 *
 * <p>对应审计报告：security-data.md B5（IP 维度限流直接信任可伪造的 X-Forwarded-For 首段，
 * 未校验前置反向代理是否可信，攻击者直连后端时可凭伪造头每次换桶绕过暴力破解限流）。</p>
 *
 * <p>黑盒观测点：通过 ArgumentCaptor 捕获传给 Redis Lua 脚本的 KEYS 列表（限流 key）。
 * 正确行为：在未处于可信代理之后时，限流主体必须取自 request.getRemoteAddr()，
 * 不得采用请求方可任意伪造的 XFF 首段。</p>
 */
@Timeout(value = 20)
class RateLimitReproTest {

    private StringRedisTemplate redis;
    private RateLimitFilter filter;

    @BeforeEach
    void setUp() {
        SecurityContextHolder.clearContext();
        redis = mock(StringRedisTemplate.class);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    /**
     * B5：auth（登录/注册）层是 IP 维度限流。直连后端时 remoteAddr 为公网非可信代理地址，
     * 伪造的 XFF 首段不得进入限流 key，否则攻击者每次换一个伪造 IP 即可绕过 10 次/分钟限制。
     */
    @Test
    @DisplayName("B5: auth 层限流 key 必须取自 remoteAddr，不得信任伪造的 XFF 首段")
    void authTierKeyMustNotTrustForgedXff() throws Exception {
        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any(), any()))
                .thenReturn(9L);

        filter = new RateLimitFilter(redis, new ObjectMapper());
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/auth/login");
        req.setRemoteAddr("203.0.113.5"); // 直连后端的公网真实地址（非可信代理网段）
        req.addHeader("X-Forwarded-For", "10.9.9.9, 203.0.113.5"); // 攻击者伪造的首段
        MockHttpServletResponse resp = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(req, resp, chain);

        @SuppressWarnings("unchecked")
        org.mockito.ArgumentCaptor<List<String>> keysCaptor =
                org.mockito.ArgumentCaptor.forClass(List.class);
        verify(redis).execute(any(RedisScript.class), keysCaptor.capture(),
                any(), eq("60000"), eq("10"), any());

        List<String> keys = keysCaptor.getValue();
        assertEquals(1, keys.size());
        String key = keys.get(0);
        assertEquals("agent:rl:auth:sw:203.0.113.5", key,
                "限流 key 必须基于真实 remoteAddr，不得使用伪造 XFF");
        assertFalse(key.contains("10.9.9.9"), "伪造的 XFF 地址不得出现在限流 key 中: " + key);
        verify(chain, times(1)).doFilter(req, resp);
    }

    /**
     * B5：chat 层在无登录上下文（匿名）时退化为 IP 维度限流，同样不得信任伪造 XFF。
     */
    @Test
    @DisplayName("B5: 匿名 chat 层兜底限流 key 也必须取自 remoteAddr")
    void anonymousChatTierKeyMustNotTrustForgedXff() throws Exception {
        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any(), any(), any()))
                .thenReturn(29L);

        filter = new RateLimitFilter(redis, new ObjectMapper());
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/chat/stream");
        req.setRemoteAddr("198.51.100.7");
        req.addHeader("X-Forwarded-For", "172.16.5.5");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(req, resp, chain);

        @SuppressWarnings("unchecked")
        org.mockito.ArgumentCaptor<List<String>> keysCaptor =
                org.mockito.ArgumentCaptor.forClass(List.class);
        verify(redis).execute(any(RedisScript.class), keysCaptor.capture(),
                any(), eq("60000"), eq("30"), any());

        List<String> keys = keysCaptor.getValue();
        assertEquals("agent:rl:chat:sw:198.51.100.7", keys.get(0),
                "匿名兜底限流 key 必须基于 remoteAddr: " + keys.get(0));
        assertFalse(keys.get(0).contains("172.16.5.5"));
    }

    /**
     * 正向守护：无 XFF 头时，限流 key 直接使用 remoteAddr（基线已有行为，锁定防回退）。
     */
    @Test
    @DisplayName("正向: 无 XFF 头时限流 key 使用 remoteAddr")
    void noXffHeaderUsesRemoteAddr() throws Exception {
        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any(), any()))
                .thenReturn(9L);

        filter = new RateLimitFilter(redis, new ObjectMapper());
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/auth/register");
        req.setRemoteAddr("203.0.113.20");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(req, resp, chain);

        @SuppressWarnings("unchecked")
        org.mockito.ArgumentCaptor<List<String>> keysCaptor =
                org.mockito.ArgumentCaptor.forClass(List.class);
        verify(redis).execute(any(RedisScript.class), keysCaptor.capture(), any(), any(), any(), any());
        assertEquals("agent:rl:auth:sw:203.0.113.20", keysCaptor.getValue().get(0));
    }
}
