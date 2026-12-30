package com.agent.platform.repro;

import com.agent.platform.common.RateLimitFilter;
import com.agent.platform.security.JwtAuthFilter;
import com.agent.platform.security.SecurityConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.cors.CorsConfiguration;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * 对抗性回归测试：CORS 配置契约。
 *
 * <p>对应审计报告：security-data.md B15 / rag-kb.md KB-13（allowedOriginPatterns("*") 与
 * allowCredentials(true) 组合：任意 Origin 可被反射并允许携带 Cookie/Authorization 凭据）。</p>
 *
 * <p>黑盒观测点：直接调用公开的 corsConfigurationSource() Bean 方法，检查 CorsConfiguration。
 * 正确行为：开启凭据携带时，不允许使用通配 Origin 模式；二者不能同时为宽松配置。
 * 修复者可收敛为显式 Origin 白名单，或在不需要凭据时关闭 allowCredentials。</p>
 */
@Timeout(value = 20)
class CorsConfigReproTest {

    @Test
    @DisplayName("B15: 通配 Origin 不得与 allowCredentials 同时开启")
    void wildcardOriginMustNotCombineWithCredentials() {
        SecurityConfig config = new SecurityConfig(
                mock(JwtAuthFilter.class), mock(RateLimitFilter.class), new ObjectMapper());

        CorsConfiguration cors = config.corsConfigurationSource()
                .getCorsConfiguration(new MockHttpServletRequest());

        assertNotNull(cors);
        boolean wildcardOrigin = cors.getAllowedOriginPatterns() != null
                && cors.getAllowedOriginPatterns().contains("*");
        assertFalse(Boolean.TRUE.equals(cors.getAllowCredentials()) && wildcardOrigin,
                "allowCredentials=true 时不允许通配 Origin 模式（任意站点可携凭据跨域调用）");
    }
}
