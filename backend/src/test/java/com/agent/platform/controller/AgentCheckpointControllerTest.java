package com.agent.platform.controller;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.common.GlobalExceptionHandler;
import com.agent.platform.entity.AiAgentCheckpoint;
import com.agent.platform.security.AuthUser;
import com.agent.platform.service.AgentCheckpointService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class AgentCheckpointControllerTest {

    private static final Long USER_ID = 1001L;

    private AgentCheckpointService service;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        service = mock(AgentCheckpointService.class);
        mvc = MockMvcBuilders.standaloneSetup(new AgentCheckpointController(service))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
        AuthUser principal = new AuthUser(USER_ID, "tester", "USER", "jti-1");
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, List.of()));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private AiAgentCheckpoint row(String key, String state) {
        AiAgentCheckpoint r = new AiAgentCheckpoint();
        r.setId(1L);
        r.setUserId(USER_ID);
        r.setCheckpointKey(key);
        r.setToolName("executeReadOnlySql");
        r.setState(state);
        return r;
    }

    @Test
    void listReturnsOwnedCheckpoints() throws Exception {
        when(service.listMine(eq(USER_ID), eq(null), eq(null))).thenReturn(List.of(row("chk_1", "APPROVED_PENDING_RESUME")));

        mvc.perform(get("/api/checkpoints"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data[0].checkpointKey").value("chk_1"));
    }

    @Test
    void listPassesStateAndLimitThrough() throws Exception {
        when(service.listMine(eq(USER_ID), eq("RESUMED"), eq(50))).thenReturn(List.of());

        mvc.perform(get("/api/checkpoints").param("state", "RESUMED").param("limit", "50"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));
        verify(service).listMine(USER_ID, "RESUMED", 50);
    }

    @Test
    void getOneReturnsOwnedCheckpoint() throws Exception {
        when(service.getMine(eq(USER_ID), eq("chk_1"))).thenReturn(row("chk_1", "RESUMED"));

        mvc.perform(get("/api/checkpoints/chk_1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.checkpointKey").value("chk_1"))
                .andExpect(jsonPath("$.data.state").value("RESUMED"));
    }

    @Test
    void resumeReturnsResultMap() throws Exception {
        when(service.resumeApproved(eq(USER_ID), eq("chk_1")))
                .thenReturn(Map.of("state", "RESUMED", "result", "SQL 执行成功（1 行）"));

        mvc.perform(post("/api/checkpoints/chk_1/resume"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.state").value("RESUMED"))
                .andExpect(jsonPath("$.data.result").value("SQL 执行成功（1 行）"));
    }

    @Test
    void conflictOnDuplicateResumeMappedTo409() throws Exception {
        when(service.resumeApproved(eq(USER_ID), eq("chk_1")))
                .thenThrow(new BusinessException(ErrorCode.CONFLICT, "该任务已被恢复或状态已变更"));

        mvc.perform(post("/api/checkpoints/chk_1/resume"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(409))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("已被恢复")));
    }

    @Test
    void missingCheckpointMappedTo404() throws Exception {
        when(service.getMine(eq(USER_ID), eq("chk_x")))
                .thenThrow(new BusinessException(ErrorCode.NOT_FOUND, "恢复任务不存在或无权访问"));

        mvc.perform(get("/api/checkpoints/chk_x"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404));
    }
}
