package com.agent.platform.mvccontract;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.controller.McpServerController;
import com.agent.platform.service.McpClientService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.security.core.context.SecurityContextHolder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Contract tests for {@code /api/mcp}. Note: scheme/endpoint validation for MCP servers lives
 * in the service layer ({@code SafeUrlValidator}), not on the DTO; the controller's job is to
 * delegate to the authenticated user and propagate service-layer failures.
 */
class McpServerControllerMvcContractTest extends AbstractMvcContractTest {

    private McpClientService mcpService;

    @BeforeEach
    void setUpController() {
        mcpService = mock(McpClientService.class);
        mockMvc = buildMvc(new McpServerController(mcpService));
    }

    @Test
    void listDelegatesToAuthenticatedUser() throws Exception {
        mockMvc.perform(get("/api/mcp"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        ArgumentCaptor<Long> userIdCaptor = ArgumentCaptor.forClass(Long.class);
        verify(mcpService).listForUser(userIdCaptor.capture());
        assertThat(userIdCaptor.getValue()).isEqualTo(AUTH_USER_ID);
    }

    @Test
    void createValidServerDelegatesAuthenticatedUserAndCapturesDto() throws Exception {
        String body = """
                {"name":"本地MCP","description":"本地工具","transportType":"SSE",
                 "endpointUrl":"http://127.0.0.1:9000/sse","headers":{"X-Token":"t"},
                 "enabled":true}
                """;

        mockMvc.perform(post("/api/mcp").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        ArgumentCaptor<Long> userIdCaptor = ArgumentCaptor.forClass(Long.class);
        ArgumentCaptor<McpClientService.SaveMcpReq> reqCaptor =
                ArgumentCaptor.forClass(McpClientService.SaveMcpReq.class);
        verify(mcpService).create(userIdCaptor.capture(), reqCaptor.capture());
        assertThat(userIdCaptor.getValue()).isEqualTo(AUTH_USER_ID);
        assertThat(reqCaptor.getValue().getEndpointUrl()).contains("127.0.0.1");
        assertThat(reqCaptor.getValue().getHeaders()).containsEntry("X-Token", "t");
    }

    @Test
    void createIgnoresForgedUserIdInBody() throws Exception {
        String body = """
                {"userId":999,"name":"本地MCP","endpointUrl":"http://127.0.0.1:9000/sse"}
                """;

        mockMvc.perform(post("/api/mcp").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        ArgumentCaptor<Long> userIdCaptor = ArgumentCaptor.forClass(Long.class);
        verify(mcpService).create(userIdCaptor.capture(), any(McpClientService.SaveMcpReq.class));
        assertThat(userIdCaptor.getValue()).isEqualTo(AUTH_USER_ID);
        assertThat(userIdCaptor.getValue()).isNotEqualTo(999L);
    }

    @Test
    void createBlankNameRejectedWith400AndServiceNeverCalled() throws Exception {
        String body = """
                {"name":"","endpointUrl":"http://127.0.0.1:9000/sse"}
                """;

        mockMvc.perform(post("/api/mcp").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message", containsString("MCP 服务名称")));

        verifyNoInteractions(mcpService);
    }

    @Test
    void createBlankEndpointUrlRejectedWith400() throws Exception {
        String body = """
                {"name":"合法","endpointUrl":"  "}
                """;

        mockMvc.perform(post("/api/mcp").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message", containsString("Endpoint URL")));

        verifyNoInteractions(mcpService);
    }

    @Test
    void updateValidServerDelegatesAuthenticatedUserAndPathId() throws Exception {
        String body = """
                {"name":"改名","endpointUrl":"http://127.0.0.1:9000/sse"}
                """;

        mockMvc.perform(put("/api/mcp/22").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        ArgumentCaptor<Long> userIdCaptor = ArgumentCaptor.forClass(Long.class);
        ArgumentCaptor<Long> idCaptor = ArgumentCaptor.forClass(Long.class);
        verify(mcpService).update(userIdCaptor.capture(), idCaptor.capture(),
                any(McpClientService.SaveMcpReq.class));
        assertThat(userIdCaptor.getValue()).isEqualTo(AUTH_USER_ID);
        assertThat(idCaptor.getValue()).isEqualTo(22L);
    }

    @Test
    void syncDelegatesAuthenticatedUserAndPathId() throws Exception {
        mockMvc.perform(post("/api/mcp/22/sync"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        ArgumentCaptor<Long> userIdCaptor = ArgumentCaptor.forClass(Long.class);
        ArgumentCaptor<Long> idCaptor = ArgumentCaptor.forClass(Long.class);
        verify(mcpService).syncTools(userIdCaptor.capture(), idCaptor.capture());
        assertThat(userIdCaptor.getValue()).isEqualTo(AUTH_USER_ID);
        assertThat(idCaptor.getValue()).isEqualTo(22L);
    }

    @Test
    void deleteDelegatesAuthenticatedUserAndPathId() throws Exception {
        mockMvc.perform(delete("/api/mcp/22"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        ArgumentCaptor<Long> userIdCaptor = ArgumentCaptor.forClass(Long.class);
        ArgumentCaptor<Long> idCaptor = ArgumentCaptor.forClass(Long.class);
        verify(mcpService).delete(userIdCaptor.capture(), idCaptor.capture());
        assertThat(userIdCaptor.getValue()).isEqualTo(AUTH_USER_ID);
        assertThat(idCaptor.getValue()).isEqualTo(22L);
    }

    @Test
    void serviceRejectsInvalidSchemeWithIllegalArgumentMappedTo400() throws Exception {
        // Real service rejects non-http(s) schemes via SafeUrlValidator throwing IllegalArgumentException;
        // the global advice maps that to 400. Controller must delegate, not swallow the error.
        when(mcpService.create(any(), any()))
                .thenThrow(new IllegalArgumentException("仅允许 http / https 协议，已拦截: file"));

        mockMvc.perform(post("/api/mcp").contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"x","endpointUrl":"file:///etc/passwd"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message", containsString("http / https")));
    }

    @Test
    void serviceMcpErrorMappedTo500WithErrorCode5003AndNoStacktrace() throws Exception {
        when(mcpService.syncTools(any(), any()))
                .thenThrow(new BusinessException(ErrorCode.MCP_ERROR, "MCP 工具发现失败: connection refused"));

        mockMvc.perform(post("/api/mcp/22/sync"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value(5003))
                .andExpect(jsonPath("$.message", containsString("connection refused")))
                .andExpect(jsonPath("$.stackTrace").doesNotExist());
    }

    @Test
    void unauthenticatedRequestReturns401AndServiceNeverCalled() throws Exception {
        SecurityContextHolder.clearContext();

        mockMvc.perform(get("/api/mcp"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401));

        verifyNoInteractions(mcpService);
    }
}
