package com.agent.platform.mvccontract;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.controller.LogController;
import com.agent.platform.service.ToolLogService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.core.context.SecurityContextHolder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Contract tests for {@code /api/logs}. The controller does not clamp pagination itself;
 * the service clamps page>=1 and size∈[1,100]. These tests pin the controller's passthrough
 * contract so that a future change leaking raw page/size into the mapper would be caught.
 */
class LogControllerMvcContractTest extends AbstractMvcContractTest {

    private ToolLogService toolLogService;

    @BeforeEach
    void setUpController() {
        toolLogService = mock(ToolLogService.class);
        mockMvc = buildMvc(new LogController(toolLogService));
    }

    @Test
    void listToolsUsesDefaultsAndDelegatesAuthenticatedUser() throws Exception {
    mockMvc.perform(get("/api/logs/tools"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        ArgumentCaptor<Long> userIdCaptor = ArgumentCaptor.forClass(Long.class);
        ArgumentCaptor<Integer> pageCaptor = ArgumentCaptor.forClass(Integer.class);
        ArgumentCaptor<Integer> sizeCaptor = ArgumentCaptor.forClass(Integer.class);
        verify(toolLogService).queryLogs(userIdCaptor.capture(), any(), any(), any(),
                pageCaptor.capture(), sizeCaptor.capture());
        assertThat(userIdCaptor.getValue()).isEqualTo(AUTH_USER_ID);
        assertThat(pageCaptor.getValue()).isEqualTo(1);
        assertThat(sizeCaptor.getValue()).isEqualTo(20);
    }

    @Test
    void listToolsPassesFilterParametersThrough() throws Exception {
        mockMvc.perform(get("/api/logs/tools")
                        .param("toolName", "agent_call")
                        .param("toolSource", "MCP")
                        .param("status", "SUCCESS"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        ArgumentCaptor<String> nameCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> sourceCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> statusCaptor = ArgumentCaptor.forClass(String.class);
        verify(toolLogService).queryLogs(any(), nameCaptor.capture(), sourceCaptor.capture(),
                statusCaptor.capture(), anyInt(), anyInt());
        assertThat(nameCaptor.getValue()).isEqualTo("agent_call");
        assertThat(sourceCaptor.getValue()).isEqualTo("MCP");
        assertThat(statusCaptor.getValue()).isEqualTo("SUCCESS");
    }

    @Test
    void negativePaginationPassedThroughRawToService() throws Exception {
        // Service clamps Math.max(1, pageNum) / Math.min(100, Math.max(1, pageSize)); the controller
        // forwards the raw values, so the captor must see -3 and -5 unchanged here.
        mockMvc.perform(get("/api/logs/tools").param("page", "-3").param("size", "-5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        ArgumentCaptor<Integer> pageCaptor = ArgumentCaptor.forClass(Integer.class);
        ArgumentCaptor<Integer> sizeCaptor = ArgumentCaptor.forClass(Integer.class);
        verify(toolLogService).queryLogs(any(), any(), any(), any(),
                pageCaptor.capture(), sizeCaptor.capture());
        assertThat(pageCaptor.getValue()).isEqualTo(-3);
        assertThat(sizeCaptor.getValue()).isEqualTo(-5);
    }

    @Test
    void oversizedSizePassedThroughRawToService() throws Exception {
        mockMvc.perform(get("/api/logs/tools").param("size", "99999"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        ArgumentCaptor<Integer> sizeCaptor = ArgumentCaptor.forClass(Integer.class);
        verify(toolLogService).queryLogs(any(), any(), any(), any(), anyInt(), sizeCaptor.capture());
        assertThat(sizeCaptor.getValue()).isEqualTo(99999);
    }

    @Test
    void statsDelegatesAuthenticatedUser() throws Exception {
        mockMvc.perform(get("/api/logs/stats"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        ArgumentCaptor<Long> userIdCaptor = ArgumentCaptor.forClass(Long.class);
        verify(toolLogService).stats(userIdCaptor.capture());
        assertThat(userIdCaptor.getValue()).isEqualTo(AUTH_USER_ID);
    }

    @Test
    void serviceBadRequestBusinessExceptionMappedTo400() throws Exception {
        when(toolLogService.queryLogs(any(), any(), any(), any(), anyInt(), anyInt()))
                .thenThrow(new BusinessException(ErrorCode.BAD_REQUEST, "非法查询条件"));

        mockMvc.perform(get("/api/logs/tools"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message", containsString("非法查询条件")))
                .andExpect(jsonPath("$.stackTrace").doesNotExist());
    }

    @Test
    void unauthenticatedRequestReturns401AndServiceNeverCalled() throws Exception {
        SecurityContextHolder.clearContext();

        mockMvc.perform(get("/api/logs/tools"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401));

        verifyNoInteractions(toolLogService);
    }
}
