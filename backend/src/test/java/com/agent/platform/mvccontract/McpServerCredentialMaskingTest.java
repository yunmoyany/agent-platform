package com.agent.platform.mvccontract;

import com.agent.platform.common.McpHeaderGuard;
import com.agent.platform.controller.McpServerController;
import com.agent.platform.entity.AiMcpServer;
import com.agent.platform.mapper.McpServerMapper;
import com.agent.platform.service.McpClientService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Controller-layer credential masking checks for {@code /api/mcp}.
 *
 * <p>Masking happens on the controller-facing VO copy only; the mocked service/entity behind it
 * is never mutated, and the runtime MCP caller still receives plaintext headers from the DB.
 */
class McpServerCredentialMaskingTest extends AbstractMvcContractTest {

    private McpClientService mcpService;
    private McpServerMapper mcpServerMapper;

    private static final String STORED_HEADERS_JSON =
            "{\"Authorization\":\"Bearer real-secret\",\"X-Api-Key\":\"key-9\","
                    + "\"Content-Type\":\"application/json\"}";

    @BeforeEach
    void setUpController() {
        mcpService = mock(McpClientService.class);
        mcpServerMapper = mock(McpServerMapper.class);
        // Default stub mirrors service decryptHeaderMap for plaintext legacy rows; encrypted cases stub explicitly.
        lenient().when(mcpService.decryptHeadersForMerge(any())).thenAnswer(inv -> {
            String json = inv.getArgument(0);
            return McpHeaderGuard.parseHeaders(json, new ObjectMapper());
        });
        mockMvc = buildMvc(new McpServerController(mcpService, mcpServerMapper, new ObjectMapper()));
    }

    private McpClientService.McpServerVO voWithPlaintextHeaders() {
        McpClientService.McpServerVO vo = new McpClientService.McpServerVO();
        vo.setId(22L);
        vo.setName("local-mcp");
        vo.setEndpointUrl("http://127.0.0.1:9000/sse");
        vo.setHeaders(Map.of(
                "Authorization", "Bearer real-secret",
                "X-Api-Key", "key-9",
                "Content-Type", "application/json"));
        return vo;
    }

    @Test
    void listMasksSensitiveHeadersKeepsNonSensitive() throws Exception {
        when(mcpService.listForUser(eq(AUTH_USER_ID))).thenReturn(List.of(voWithPlaintextHeaders()));

        mockMvc.perform(get("/api/mcp"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data[0].headers.Authorization").value("******"))
                .andExpect(jsonPath("$.data[0].headers['X-Api-Key']").value("******"))
                .andExpect(jsonPath("$.data[0].headers['Content-Type']").value("application/json"));
    }

    @Test
    void createResponseMasksSensitiveHeaders() throws Exception {
        when(mcpService.create(eq(AUTH_USER_ID), any())).thenReturn(voWithPlaintextHeaders());

        String body = """
                {"name":"本地MCP","endpointUrl":"http://127.0.0.1:9000/sse",
                 "headers":{"Authorization":"Bearer sk-abc"}}
                """;
        mockMvc.perform(post("/api/mcp").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.headers.Authorization").value("******"))
                .andExpect(jsonPath("$.data.headers['Content-Type']").value("application/json"));
    }

    @Test
    void updateMaskedSensitiveHeadersKeepStoredOriginal() throws Exception {
        AiMcpServer existing = new AiMcpServer();
        existing.setId(22L);
        existing.setHeadersJson(STORED_HEADERS_JSON);
        when(mcpServerMapper.selectById(22L)).thenReturn(existing);
        when(mcpService.update(eq(AUTH_USER_ID), eq(22L), any())).thenReturn(voWithPlaintextHeaders());

        String body = """
                {"name":"改名","endpointUrl":"http://127.0.0.1:9000/sse",
                 "headers":{"Authorization":"******","X-Api-Key":"******","Content-Type":"application/json"}}
                """;
        mockMvc.perform(put("/api/mcp/22").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.headers.Authorization").value("******"))
                .andExpect(jsonPath("$.data.headers['X-Api-Key']").value("******"))
                .andExpect(jsonPath("$.data.headers['Content-Type']").value("application/json"));

        ArgumentCaptor<McpClientService.SaveMcpReq> captor =
                ArgumentCaptor.forClass(McpClientService.SaveMcpReq.class);
        verify(mcpService).update(eq(AUTH_USER_ID), eq(22L), captor.capture());
        Map<String, String> persisted = captor.getValue().getHeaders();
        assertThat(persisted).containsEntry("Authorization", "Bearer real-secret");
        assertThat(persisted).containsEntry("X-Api-Key", "key-9");
        assertThat(persisted).containsEntry("Content-Type", "application/json");
    }

    @Test
    void updateNewSensitiveValueIsPersistedAndStoredOthersKept() throws Exception {
        AiMcpServer existing = new AiMcpServer();
        existing.setId(22L);
        existing.setHeadersJson(STORED_HEADERS_JSON);
        when(mcpServerMapper.selectById(22L)).thenReturn(existing);
        when(mcpService.update(eq(AUTH_USER_ID), eq(22L), any())).thenReturn(voWithPlaintextHeaders());

        String body = """
                {"name":"改名","endpointUrl":"http://127.0.0.1:9000/sse",
                 "headers":{"Authorization":"Bearer new-xyz","Content-Type":"application/json"}}
                """;
        mockMvc.perform(put("/api/mcp/22").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk());

        ArgumentCaptor<McpClientService.SaveMcpReq> captor =
                ArgumentCaptor.forClass(McpClientService.SaveMcpReq.class);
        verify(mcpService).update(eq(AUTH_USER_ID), eq(22L), captor.capture());
        Map<String, String> persisted = captor.getValue().getHeaders();
        assertThat(persisted).containsEntry("Authorization", "Bearer new-xyz");
        // Non-submitted stored header is preserved, not wiped.
        assertThat(persisted).containsEntry("X-Api-Key", "key-9");
        assertThat(persisted).containsEntry("Content-Type", "application/json");
    }

    @Test
    void updateWithoutHeadersPayloadKeepsStoredHeaders() throws Exception {
        AiMcpServer existing = new AiMcpServer();
        existing.setId(22L);
        existing.setHeadersJson(STORED_HEADERS_JSON);
        when(mcpServerMapper.selectById(22L)).thenReturn(existing);
        when(mcpService.update(eq(AUTH_USER_ID), eq(22L), any())).thenReturn(voWithPlaintextHeaders());

        String body = """
                {"name":"改名","endpointUrl":"http://127.0.0.1:9000/sse"}
                """;
        mockMvc.perform(put("/api/mcp/22").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk());

        ArgumentCaptor<McpClientService.SaveMcpReq> captor =
                ArgumentCaptor.forClass(McpClientService.SaveMcpReq.class);
        verify(mcpService).update(eq(AUTH_USER_ID), eq(22L), captor.capture());
        Map<String, String> persisted = captor.getValue().getHeaders();
        assertThat(persisted).containsEntry("Authorization", "Bearer real-secret");
        assertThat(persisted).containsEntry("X-Api-Key", "key-9");
        assertThat(persisted).containsEntry("Content-Type", "application/json");
    }

    @Test
    void syncResponseMasksSensitiveHeaders() throws Exception {
        when(mcpService.syncTools(eq(AUTH_USER_ID), eq(22L))).thenReturn(voWithPlaintextHeaders());

        mockMvc.perform(post("/api/mcp/22/sync"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.headers.Authorization").value("******"))
                .andExpect(jsonPath("$.data.headers['X-Api-Key']").value("******"));
    }
}
