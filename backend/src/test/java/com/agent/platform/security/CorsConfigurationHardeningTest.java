package com.agent.platform.security;

import com.agent.platform.common.RateLimitFilter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.cors.CorsConfiguration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * CORS hardening regression: with credential transport via the Authorization header, origins
 * must be an explicit non-empty whitelist; a wildcard origin must never combine with
 * {@code allowCredentials=true}, and a misconfigured env {@code *} entry is dropped defensively.
 */
class CorsConfigurationHardeningTest {

    private SecurityConfig newConfig(String origins) {
        SecurityConfig config = new SecurityConfig(
                mock(JwtAuthFilter.class), mock(RateLimitFilter.class), new ObjectMapper());
        ReflectionTestUtils.setField(config, "corsAllowedOrigins", origins);
        return config;
    }

    private CorsConfiguration corsOf(SecurityConfig config) {
        return config.corsConfigurationSource().getCorsConfiguration(new MockHttpServletRequest());
    }

    @Test
    void defaultConfigUsesExplicitOriginsAndNoWildcard() {
        CorsConfiguration cors = corsOf(newConfig(
                "http://localhost:8080,http://localhost:5175,http://127.0.0.1:8080,http://127.0.0.1:5175"));

        assertNotNull(cors);
        assertFalse(cors.getAllowedOrigins().isEmpty());
        assertTrue(cors.getAllowedOrigins().stream().noneMatch("*"::equals));
        boolean wildcardPattern = cors.getAllowedOriginPatterns() != null
                && cors.getAllowedOriginPatterns().contains("*");
        assertFalse(Boolean.TRUE.equals(cors.getAllowCredentials()) && wildcardPattern,
                "allowCredentials=true must not combine with a wildcard origin pattern");
    }

    @Test
    void wildcardEnvEntryIsDroppedInsteadOfRegisteredAsWildcard() {
        CorsConfiguration cors = corsOf(newConfig("*"));

        assertNotNull(cors);
        assertTrue(cors.getAllowedOrigins().isEmpty(), "wildcard '*' origin must be dropped");
        assertFalse(Boolean.TRUE.equals(cors.getAllowCredentials())
                && cors.getAllowedOriginPatterns() != null
                && cors.getAllowedOriginPatterns().contains("*"));
    }

    @Test
    void mixedListKeepsExplicitOriginsAndStripsWildcard() {
        CorsConfiguration cors = corsOf(newConfig("http://localhost:5175,*,http://127.0.0.1:5175"));

        assertEquals(2, cors.getAllowedOrigins().size());
        assertTrue(cors.getAllowedOrigins().contains("http://localhost:5175"));
        assertTrue(cors.getAllowedOrigins().contains("http://127.0.0.1:5175"));
    }
}
