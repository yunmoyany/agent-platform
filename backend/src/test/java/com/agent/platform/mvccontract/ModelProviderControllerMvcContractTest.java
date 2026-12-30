package com.agent.platform.mvccontract;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.controller.ModelProviderController;
import com.agent.platform.service.ModelProviderService;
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
 * Contract tests for {@code /api/providers}: Bean Validation 400s, authenticated-user delegation
 * (no IDOR), fetch-models passthrough, and BusinessException → HTTP status mapping.
 */
class ModelProviderControllerMvcContractTest extends AbstractMvcContractTest {

    private ModelProviderService providerService;

    @BeforeEach
    void setUpController() {
        providerService = mock(ModelProviderService.class);
        mockMvc = buildMvc(new ModelProviderController(providerService));
    }

    @Test
    void listDelegatesToAuthenticatedUser() throws Exception {
        mockMvc.perform(get("/api/providers"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        ArgumentCaptor<Long> userIdCaptor = ArgumentCaptor.forClass(Long.class);
        verify(providerService).listForUser(userIdCaptor.capture());
        assertThat(userIdCaptor.getValue()).isEqualTo(AUTH_USER_ID);
    }

    @Test
    void createValidProviderDelegatesAuthenticatedUserAndCapturesDto() throws Exception {
        String body = """
                {"name":"通义","providerType":"DASHSCOPE",
                 "baseUrl":"https://dashscope.aliyuncs.com",
                 "completionsPath":"/compatible-mode/v1/chat/completions",
                 "apiKey":"sk-secret","defaultModel":"qwen-plus",
                 "models":["qwen-plus"],"enabled":true}
                """;

        mockMvc.perform(post("/api/providers").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        ArgumentCaptor<Long> userIdCaptor = ArgumentCaptor.forClass(Long.class);
        ArgumentCaptor<ModelProviderService.SaveProviderReq> reqCaptor =
                ArgumentCaptor.forClass(ModelProviderService.SaveProviderReq.class);
        verify(providerService).create(userIdCaptor.capture(), reqCaptor.capture());
        assertThat(userIdCaptor.getValue()).isEqualTo(AUTH_USER_ID);
        assertThat(reqCaptor.getValue().getBaseUrl()).startsWith("https://");
        assertThat(reqCaptor.getValue().getDefaultModel()).isEqualTo("qwen-plus");
    }

    @Test
    void createIgnoresForgedUserIdInBody() throws Exception {
        String body = """
                {"userId":999,"name":"通义","baseUrl":"https://example.com",
                 "defaultModel":"qwen-plus"}
                """;

        mockMvc.perform(post("/api/providers").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        ArgumentCaptor<Long> userIdCaptor = ArgumentCaptor.forClass(Long.class);
        verify(providerService).create(userIdCaptor.capture(), any(ModelProviderService.SaveProviderReq.class));
        assertThat(userIdCaptor.getValue()).isEqualTo(AUTH_USER_ID);
        assertThat(userIdCaptor.getValue()).isNotEqualTo(999L);
    }

    @Test
    void createBlankNameRejectedWith400AndServiceNeverCalled() throws Exception {
        String body = """
                {"name":"","baseUrl":"https://example.com","defaultModel":"m"}
                """;

        mockMvc.perform(post("/api/providers").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message", containsString("供应商名称")));

        verifyNoInteractions(providerService);
    }

    @Test
    void createBlankBaseUrlRejectedWith400() throws Exception {
        String body = """
                {"name":"合法","baseUrl":"  ","defaultModel":"m"}
                """;

        mockMvc.perform(post("/api/providers").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message", containsString("Base URL")));

        verifyNoInteractions(providerService);
    }

    @Test
    void createBaseUrlExceedingMaxLengthRejectedWith400() throws Exception {
        String longUrl = "https://example.com/" + "x".repeat(256);
        String body = "{\"name\":\"合法\",\"baseUrl\":\"" + longUrl + "\",\"defaultModel\":\"m\"}";

        mockMvc.perform(post("/api/providers").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));

        verifyNoInteractions(providerService);
    }

    @Test
    void updateValidProviderDelegatesAuthenticatedUserAndPathId() throws Exception {
        String body = """
                {"name":"改名","baseUrl":"https://example.com","defaultModel":"m"}
                """;

        mockMvc.perform(put("/api/providers/33").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        ArgumentCaptor<Long> userIdCaptor = ArgumentCaptor.forClass(Long.class);
        ArgumentCaptor<Long> idCaptor = ArgumentCaptor.forClass(Long.class);
        verify(providerService).update(userIdCaptor.capture(), idCaptor.capture(),
                any(ModelProviderService.SaveProviderReq.class));
        assertThat(userIdCaptor.getValue()).isEqualTo(AUTH_USER_ID);
        assertThat(idCaptor.getValue()).isEqualTo(33L);
    }

    @Test
    void deleteDelegatesAuthenticatedUserAndPathId() throws Exception {
        mockMvc.perform(delete("/api/providers/33"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        ArgumentCaptor<Long> userIdCaptor = ArgumentCaptor.forClass(Long.class);
        ArgumentCaptor<Long> idCaptor = ArgumentCaptor.forClass(Long.class);
        verify(providerService).delete(userIdCaptor.capture(), idCaptor.capture());
        assertThat(userIdCaptor.getValue()).isEqualTo(AUTH_USER_ID);
        assertThat(idCaptor.getValue()).isEqualTo(33L);
    }

    @Test
    void fetchModelsPassesBaseUrlAndApiKeyFromBodyMap() throws Exception {
        String body = """
                {"baseUrl":"https://remote.example.com/v1","apiKey":"sk-call"}
                """;

        mockMvc.perform(post("/api/providers/fetch-models").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        ArgumentCaptor<String> urlCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
        verify(providerService).fetchRemoteModels(urlCaptor.capture(), keyCaptor.capture());
        assertThat(urlCaptor.getValue()).isEqualTo("https://remote.example.com/v1");
        assertThat(keyCaptor.getValue()).isEqualTo("sk-call");
    }

    @Test
    void conflictBusinessExceptionMappedTo409() throws Exception {
        when(providerService.create(any(), any()))
                .thenThrow(new BusinessException(ErrorCode.CONFLICT, "供应商已存在"));

        mockMvc.perform(post("/api/providers").contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"x","baseUrl":"https://e.com","defaultModel":"m"}
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(409))
                .andExpect(jsonPath("$.message", containsString("已存在")))
                .andExpect(jsonPath("$.stackTrace").doesNotExist());
    }

    @Test
    void unauthenticatedRequestReturns401AndServiceNeverCalled() throws Exception {
        SecurityContextHolder.clearContext();

        mockMvc.perform(get("/api/providers"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401));

        verifyNoInteractions(providerService);
    }
}
