package com.agent.platform.controller;

import com.agent.platform.common.GlobalExceptionHandler;
import com.agent.platform.common.RateLimitFilter;
import com.agent.platform.common.TraceIdFilter;
import com.agent.platform.service.AuthService;
import com.agent.platform.service.HistoryService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.hamcrest.Matchers.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * End-to-end MockMvc HTTP slice tests verifying Bean Validation (400), GlobalExceptionHandler
 * internal error masking (500 + TraceId only), TraceIdFilter CRLF sanitization, and
 * Route-Tiered Lua RateLimitFilter (429) wired together as a real Servlet filter pipeline.
 */
class SecurityAndValidationMvcTest {

    @SuppressWarnings("unchecked")
    private MockMvc buildMvc(AuthService authService, HistoryService historyService, Long rateLimitResult) {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any(), any())).thenReturn(rateLimitResult);

        return MockMvcBuilders
                .standaloneSetup(new AuthController(authService), new SessionController(historyService))
                .setControllerAdvice(new GlobalExceptionHandler())
                .addFilters(new TraceIdFilter(), new RateLimitFilter(redis, new ObjectMapper()))
                .build();
    }

    @Test
    void returns400OnBlankLoginPayloadAndSanitizesCrlfTraceHeader() throws Exception {
        MockMvc mvc = buildMvc(mock(AuthService.class), mock(HistoryService.class), 9L);

        mvc.perform(post("/api/auth/login")
                        .header(TraceIdFilter.TRACE_ID_HEADER, "evil\r\nINJECTED_LOG")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"\",\"password\":\"\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(header().string(TraceIdFilter.TRACE_ID_HEADER, matchesPattern("^[a-f0-9]{16}$")))
                .andExpect(header().string("X-RateLimit-Policy", "auth;10;w=60"))
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message", containsString("不能为空")));
    }

    @Test
    void returns400OnBlankSessionRenameTitleInsteadOfNpe500() throws Exception {
        MockMvc mvc = buildMvc(mock(AuthService.class), mock(HistoryService.class), 29L);

        mvc.perform(put("/api/session/42/title")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"   \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message", containsString("会话标题不能为空")));
    }

    @Test
    void masksRawDatabaseDetailsOnUnhandled500AndExposesOnlyTraceId() throws Exception {
        AuthService authService = mock(AuthService.class);
        when(authService.login(any(), any()))
                .thenThrow(new RuntimeException("jdbc:mysql://internal-secret-db:3306/agent_platform failed"));
        MockMvc mvc = buildMvc(authService, mock(HistoryService.class), 9L);

        mvc.perform(post("/api/auth/login")
                        .header(TraceIdFilter.TRACE_ID_HEADER, "trace_safe_001")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"admin123\"}"))
                .andExpect(status().isInternalServerError())
                .andExpect(header().string(TraceIdFilter.TRACE_ID_HEADER, "trace_safe_001"))
                .andExpect(jsonPath("$.message", containsString("trace_safe_001")))
                .andExpect(jsonPath("$.message", not(containsString("jdbc:mysql"))));
    }

    @Test
    void rejectsBruteForceLoginWith429BeforeControllerInvocation() throws Exception {
        AuthService authService = mock(AuthService.class);
        MockMvc mvc = buildMvc(authService, mock(HistoryService.class), -1L);

        mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"wrong\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("X-RateLimit-Policy", "auth;10;w=60"))
                .andExpect(header().string("Retry-After", "60"));

        verifyNoInteractions(authService);
    }
}
