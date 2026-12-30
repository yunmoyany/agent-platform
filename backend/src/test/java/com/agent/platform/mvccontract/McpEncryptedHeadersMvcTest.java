package com.agent.platform.mvccontract;

import com.agent.platform.common.CryptoUtil;
import com.agent.platform.controller.McpServerController;
import com.agent.platform.entity.AiMcpServer;
import com.agent.platform.mapper.McpServerMapper;
import com.agent.platform.service.McpClientService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * End-to-end (MockMvc + real {@link McpClientService} + real AES-256-GCM {@link CryptoUtil}) checks that
 * the controller pre-merge never misreads an encrypted {@code headersJson} envelope as plaintext JSON.
 */
class McpEncryptedHeadersMvcTest extends AbstractMvcContractTest {

    private static final String CRYPTO_SECRET = "mcp-mvc-test-secret-2026";

    private McpServerMapper mapper;
    private CryptoUtil crypto;

    @BeforeEach
    void setUpService() {
        mapper = mock(McpServerMapper.class);
        crypto = new CryptoUtil(CRYPTO_SECRET);
        ObjectMapper objectMapper = new ObjectMapper();
        McpClientService service = new McpClientService(mapper, objectMapper);
        service.setCryptoUtil(crypto);
        mockMvc = buildMvc(new McpServerController(service, mapper, objectMapper));
    }

    private AiMcpServer encryptedServer() {
        AiMcpServer s = new AiMcpServer();
        s.setId(31L);
        s.setUserId(AUTH_USER_ID);
        s.setName("mcp-enc");
        s.setTransportType("SSE");
        s.setEndpointUrl("http://93.184.216.34:8080/sse");
        s.setEnabled(1);
        s.setHeadersJson(crypto.encrypt(
                "{\"Authorization\":\"Bearer original-secret\",\"X-Api-Key\":\"original-key\","
                        + "\"Content-Type\":\"application/json\"}"));
        return s;
    }

    @Test
    void updateWithMaskedHeadersOnEncryptedRowKeepsRealSecretsAndReencrypts() throws Exception {
        AiMcpServer existing = encryptedServer();
        when(mapper.selectById(31L)).thenReturn(existing);
        when(mapper.updateById(any(AiMcpServer.class))).thenReturn(1);

        String body = """
                {"name":"mcp-renamed","endpointUrl":"http://93.184.216.34:8080/sse","transportType":"SSE",
                 "headers":{"Authorization":"******","X-Api-Key":"******","Content-Type":"application/json"}}
                """;

        mockMvc.perform(put("/api/mcp/31").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.headers.Authorization").value("******"))
                .andExpect(jsonPath("$.data.headers['X-Api-Key']").value("******"))
                .andExpect(jsonPath("$.data.headers['Content-Type']").value("application/json"));

        ArgumentCaptor<AiMcpServer> captor = ArgumentCaptor.forClass(AiMcpServer.class);
        verify(mapper).updateById(captor.capture());
        String persisted = captor.getValue().getHeadersJson();
        assertThat(persisted).startsWith("enc::");
        assertThat(persisted).doesNotContain("original-secret").doesNotContain("original-key").doesNotContain("******");
        assertThat(crypto.decrypt(persisted))
                .contains("Bearer original-secret")
                .contains("original-key");
    }

    @Test
    void listOnEncryptedRowMasksSecretsAndNeverReturnsEnvelope() throws Exception {
        AiMcpServer existing = encryptedServer();
        when(mapper.selectList(any())).thenReturn(java.util.List.of(existing));

        mockMvc.perform(get("/api/mcp"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].headers.Authorization").value("******"))
                .andExpect(jsonPath("$.data[0].headers['X-Api-Key']").value("******"))
                .andExpect(jsonPath("$.data[0].headers['Content-Type']").value("application/json"));
    }
}
