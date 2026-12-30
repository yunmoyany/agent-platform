package com.agent.platform.service;

import com.agent.platform.common.BusinessException;
import com.agent.platform.entity.AiAgent;
import com.agent.platform.entity.AiMcpServer;
import com.agent.platform.mapper.AgentMapper;
import com.agent.platform.mapper.KnowledgeBaseMapper;
import com.agent.platform.mapper.McpServerMapper;
import com.agent.platform.mapper.ModelProviderMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Save-side authorization for MCP servers bound to an Agent: another user's private MCP server
 * must be rejected on both create and update, while an owned server and unknown ids pass through
 * to runtime filtering. Also verifies the Agent VO never exposes MCP headers / credentials.
 *
 * <p>Runtime layer re-scopes MCP servers by userId in {@code McpClientService.buildToolCallbacks};
 * these tests close the save-side entry so foreign server ids are never persisted.</p>
 */
class AgentMcpBindingOwnershipTest {

    private static final long CURRENT_USER = 7L;
    private static final long FOREIGN_USER = 999L;

    private AgentMapper agentMapper;
    private KnowledgeBaseMapper knowledgeBaseMapper;
    private ModelProviderMapper modelProviderMapper;
    private McpServerMapper mcpServerMapper;
    private AgentService agentService;

    @BeforeEach
    void setUp() {
        agentMapper = mock(AgentMapper.class);
        knowledgeBaseMapper = mock(KnowledgeBaseMapper.class);
        modelProviderMapper = mock(ModelProviderMapper.class);
        mcpServerMapper = mock(McpServerMapper.class);
        agentService = new AgentService(agentMapper, knowledgeBaseMapper, modelProviderMapper, new ObjectMapper());
        agentService.setMcpServerMapper(mcpServerMapper);
    }

    private AgentService.SaveAgentReq baseReq() {
        AgentService.SaveAgentReq req = new AgentService.SaveAgentReq();
        req.setName("test-agent");
        return req;
    }

    private AgentService.SaveAgentReq reqWithMcp(Long serverId) {
        AgentService.SaveAgentReq req = baseReq();
        req.setMcpServerIds(serverId == null ? null : List.of(serverId));
        return req;
    }

    private AiMcpServer foreignServer() {
        AiMcpServer server = new AiMcpServer();
        server.setId(300L);
        server.setUserId(FOREIGN_USER);
        return server;
    }

    private AiMcpServer ownedServer() {
        AiMcpServer server = new AiMcpServer();
        server.setId(301L);
        server.setUserId(CURRENT_USER);
        return server;
    }

    @Test
    void bindForeignPrivateMcpIsRejected() {
        when(mcpServerMapper.selectById(300L)).thenReturn(foreignServer());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> agentService.create(CURRENT_USER, reqWithMcp(300L)));
        assertEquals("FORBIDDEN", ex.getErrorCode().name());
        verify(agentMapper, never()).insert(any(AiAgent.class));
    }

    @Test
    void bindNullOwnerMcpIsRejected() {
        AiMcpServer orphan = new AiMcpServer();
        orphan.setId(302L);
        orphan.setUserId(null);
        when(mcpServerMapper.selectById(302L)).thenReturn(orphan);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> agentService.create(CURRENT_USER, reqWithMcp(302L)));
        assertEquals("FORBIDDEN", ex.getErrorCode().name());
        verify(agentMapper, never()).insert(any(AiAgent.class));
    }

    @Test
    void bindOwnedMcpIsAllowed() {
        when(mcpServerMapper.selectById(301L)).thenReturn(ownedServer());

        agentService.create(CURRENT_USER, reqWithMcp(301L));
        verify(agentMapper).insert(any(AiAgent.class));
    }

    @Test
    void unknownMcpIdIsAllowedThroughToRuntimeFiltering() {
        // Mock unstubbed -> selectById returns null; unknown ids must not be rejected at bind time.
        agentService.create(CURRENT_USER, reqWithMcp(404L));
        verify(agentMapper).insert(any(AiAgent.class));
    }

    @Test
    void updateRejectsForeignPrivateMcpWithoutWriting() {
        AiAgent existing = new AiAgent();
        existing.setId(1L);
        existing.setUserId(CURRENT_USER);
        when(agentMapper.selectById(1L)).thenReturn(existing);
        when(mcpServerMapper.selectById(300L)).thenReturn(foreignServer());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> agentService.update(CURRENT_USER, 1L, reqWithMcp(300L)));
        assertEquals("FORBIDDEN", ex.getErrorCode().name());
        verify(agentMapper, never()).updateById(any(AiAgent.class));
    }

    @Test
    void bindOwnedMcpAndSystemProviderAreAcceptedTogether() {
        com.agent.platform.entity.AiModelProvider system = new com.agent.platform.entity.AiModelProvider();
        system.setId(201L);
        system.setUserId(FOREIGN_USER);
        system.setIsSystem(1);
        system.setEnabled(1);
        when(modelProviderMapper.selectById(201L)).thenReturn(system);
        when(mcpServerMapper.selectById(301L)).thenReturn(ownedServer());

        AgentService.SaveAgentReq req = reqWithMcp(301L);
        req.setProviderId(201L);
        agentService.create(CURRENT_USER, req);
        verify(agentMapper).insert(any(AiAgent.class));
    }

    @Test
    void agentVoDoesNotExposeMcpHeadersOrCredentials() {
        AiAgent agent = new AiAgent();
        agent.setId(1L);
        agent.setUserId(CURRENT_USER);
        agent.setName("owner-agent");
        agent.setMcpServerIdsJson("[301]");
        AgentService.AgentVO vo = agentService.toVO(agent);

        for (Field field : AgentService.AgentVO.class.getDeclaredFields()) {
            String name = field.getName().toLowerCase();
            assertFalse(name.contains("header"), "VO must not carry MCP headers: " + field.getName());
            assertFalse(name.contains("apikey") || name.contains("secret") || name.contains("token"),
                    "VO must not carry credentials: " + field.getName());
        }
    }
}
