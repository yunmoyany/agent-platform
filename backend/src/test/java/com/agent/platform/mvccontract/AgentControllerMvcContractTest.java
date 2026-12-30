package com.agent.platform.mvccontract;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.controller.AgentController;
import com.agent.platform.service.AgentService;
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
 * Contract tests for {@code /api/agents}: Bean Validation 400s, authenticated-user delegation
 * (no IDOR via forged {@code userId} in body), and BusinessException → HTTP status mapping.
 */
class AgentControllerMvcContractTest extends AbstractMvcContractTest {

    private AgentService agentService;

    @BeforeEach
    void setUpController() {
        agentService = mock(AgentService.class);
        mockMvc = buildMvc(new AgentController(agentService));
    }

    @Test
    void listDelegatesToAuthenticatedUser() throws Exception {
        mockMvc.perform(get("/api/agents"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        ArgumentCaptor<Long> userIdCaptor = ArgumentCaptor.forClass(Long.class);
        verify(agentService).listForUser(userIdCaptor.capture());
        assertThat(userIdCaptor.getValue()).isEqualTo(AUTH_USER_ID);
    }

    @Test
    void createValidAgentDelegatesAuthenticatedUserAndCapturesDto() throws Exception {
        String body = """
                {"name":"客服助手","description":"售后问答","systemPrompt":"你是售后助手",
                 "providerId":7,"modelName":"qwen-plus","temperature":0.7,
                 "maxHistory":20,"ragTopK":5,"ragThreshold":0.35,
                 "enabledTools":["search"]}
                """;

        mockMvc.perform(post("/api/agents").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        ArgumentCaptor<Long> userIdCaptor = ArgumentCaptor.forClass(Long.class);
        ArgumentCaptor<AgentService.SaveAgentReq> reqCaptor =
                ArgumentCaptor.forClass(AgentService.SaveAgentReq.class);
        verify(agentService).create(userIdCaptor.capture(), reqCaptor.capture());
        assertThat(userIdCaptor.getValue()).isEqualTo(AUTH_USER_ID);
        assertThat(reqCaptor.getValue().getName()).isEqualTo("客服助手");
        assertThat(reqCaptor.getValue().getProviderId()).isEqualTo(7L);
    }

    @Test
    void createIgnoresForgedUserIdInBodyAndDoesNotOverrideCurrentUser() throws Exception {
        // IDOR contract: the DTO has no userId field; even if the client posts userId=999,
        // the service must still receive the authenticated principal.
        String body = """
                {"userId":999,"name":"客服助手","providerId":7,"modelName":"qwen-plus",
                 "temperature":0.7,"maxHistory":20,"ragTopK":5,"ragThreshold":0.35}
                """;

        mockMvc.perform(post("/api/agents").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        ArgumentCaptor<Long> userIdCaptor = ArgumentCaptor.forClass(Long.class);
        verify(agentService).create(userIdCaptor.capture(), any(AgentService.SaveAgentReq.class));
        assertThat(userIdCaptor.getValue()).isEqualTo(AUTH_USER_ID);
        assertThat(userIdCaptor.getValue()).isNotEqualTo(999L);
    }

    @Test
    void createBlankNameRejectedWith400AndServiceNeverCalled() throws Exception {
        String body = """
                {"name":"   ","providerId":7,"modelName":"qwen-plus"}
                """;

        mockMvc.perform(post("/api/agents").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message", containsString("智能体名称")));

        verifyNoInteractions(agentService);
    }

    @Test
    void createNameExceedingMaxLengthRejectedWith400() throws Exception {
        String longName = "a".repeat(101);
        String body = "{\"name\":\"" + longName + "\",\"providerId\":7}";

        mockMvc.perform(post("/api/agents").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message", containsString("100")));

        verifyNoInteractions(agentService);
    }

    @Test
    void createDescriptionExceedingMaxLengthRejectedWith400() throws Exception {
        String longDescription = "d".repeat(301);
        String body = "{\"name\":\"合法名称\",\"description\":\"" + longDescription + "\"}";

        mockMvc.perform(post("/api/agents").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));

        verifyNoInteractions(agentService);
    }

    @Test
    void createMissingRequiredNameRejectedWith400() throws Exception {
        mockMvc.perform(post("/api/agents").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));

        verifyNoInteractions(agentService);
    }

    @Test
    void updateValidAgentDelegatesAuthenticatedUserAndPathId() throws Exception {
        String body = """
                {"name":"改个名","providerId":7,"modelName":"qwen-plus"}
                """;

        mockMvc.perform(put("/api/agents/55").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        ArgumentCaptor<Long> userIdCaptor = ArgumentCaptor.forClass(Long.class);
        ArgumentCaptor<Long> idCaptor = ArgumentCaptor.forClass(Long.class);
        verify(agentService).update(userIdCaptor.capture(), idCaptor.capture(),
                any(AgentService.SaveAgentReq.class));
        assertThat(userIdCaptor.getValue()).isEqualTo(AUTH_USER_ID);
        assertThat(idCaptor.getValue()).isEqualTo(55L);
    }

    @Test
    void deleteDelegatesAuthenticatedUserAndPathId() throws Exception {
        mockMvc.perform(delete("/api/agents/55"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        ArgumentCaptor<Long> userIdCaptor = ArgumentCaptor.forClass(Long.class);
        ArgumentCaptor<Long> idCaptor = ArgumentCaptor.forClass(Long.class);
        verify(agentService).delete(userIdCaptor.capture(), idCaptor.capture());
        assertThat(userIdCaptor.getValue()).isEqualTo(AUTH_USER_ID);
        assertThat(idCaptor.getValue()).isEqualTo(55L);
    }

    @Test
    void serviceNotFoundBusinessExceptionMappedTo404WithoutStacktrace() throws Exception {
        when(agentService.create(any(), any()))
                .thenThrow(new BusinessException(ErrorCode.NOT_FOUND, "智能体不存在"));

        mockMvc.perform(post("/api/agents").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"x\",\"providerId\":7}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404))
                .andExpect(jsonPath("$.message", containsString("智能体不存在")))
                .andExpect(jsonPath("$.stackTrace").doesNotExist());
    }

    @Test
    void serviceForbiddenBusinessExceptionMappedTo403() throws Exception {
        when(agentService.update(any(), any(), any()))
                .thenThrow(new BusinessException(ErrorCode.FORBIDDEN, "无权操作该智能体"));

        mockMvc.perform(put("/api/agents/55").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"x\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(403))
                .andExpect(jsonPath("$.message", containsString("无权")));
    }

    @Test
    void unauthenticatedRequestReturns401AndServiceNeverCalled() throws Exception {
        SecurityContextHolder.clearContext();

        mockMvc.perform(get("/api/agents"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401));

        verifyNoInteractions(agentService);
    }
}
