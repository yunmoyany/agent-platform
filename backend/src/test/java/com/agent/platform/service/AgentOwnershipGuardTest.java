package com.agent.platform.service;

import com.agent.platform.common.BusinessException;
import com.agent.platform.entity.AiAgent;
import com.agent.platform.entity.AiKnowledgeBase;
import com.agent.platform.entity.AiModelProvider;
import com.agent.platform.mapper.AgentMapper;
import com.agent.platform.mapper.KnowledgeBaseMapper;
import com.agent.platform.mapper.ModelProviderMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * AgentOwnershipGuardTest: verifies Agent create/update rejects binding another user's private KB
 * or non-system private provider (FORBIDDEN), while owned KB / system provider / unknown ids pass.
 * Retrieval/runtime layer already filters by userId, so this guards against dirty associations only.
 */
class AgentOwnershipGuardTest {

    private static final long CURRENT_USER = 7L;
    private static final long FOREIGN_USER = 999L;

    private AgentMapper agentMapper;
    private KnowledgeBaseMapper knowledgeBaseMapper;
    private ModelProviderMapper modelProviderMapper;
    private AgentService agentService;

    @BeforeEach
    void setUp() {
        agentMapper = mock(AgentMapper.class);
        knowledgeBaseMapper = mock(KnowledgeBaseMapper.class);
        modelProviderMapper = mock(ModelProviderMapper.class);
        agentService = new AgentService(agentMapper, knowledgeBaseMapper, modelProviderMapper, new ObjectMapper());
    }

    private AgentService.SaveAgentReq reqWithKb(Long kbId) {
        AgentService.SaveAgentReq req = baseReq();
        req.setKbIds(kbId == null ? null : List.of(kbId));
        return req;
    }

    private AgentService.SaveAgentReq reqWithProvider(Long providerId) {
        AgentService.SaveAgentReq req = baseReq();
        req.setProviderId(providerId);
        return req;
    }

    private AgentService.SaveAgentReq baseReq() {
        AgentService.SaveAgentReq req = new AgentService.SaveAgentReq();
        req.setName("test-agent");
        return req;
    }

    private AiKnowledgeBase foreignKb() {
        AiKnowledgeBase kb = new AiKnowledgeBase();
        kb.setId(100L);
        kb.setUserId(FOREIGN_USER);
        return kb;
    }

    private AiModelProvider foreignProvider() {
        AiModelProvider p = new AiModelProvider();
        p.setId(200L);
        p.setUserId(FOREIGN_USER);
        p.setIsSystem(0);
        p.setEnabled(1);
        return p;
    }

    @Test
    void bindForeignPrivateKbIsRejected() {
        when(knowledgeBaseMapper.selectById(100L)).thenReturn(foreignKb());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> agentService.create(CURRENT_USER, reqWithKb(100L)));
        assertEquals("FORBIDDEN", ex.getErrorCode().name());
        verify(agentMapper, never()).insert(any(AiAgent.class));
    }

    @Test
    void bindForeignPrivateProviderIsRejected() {
        when(modelProviderMapper.selectById(200L)).thenReturn(foreignProvider());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> agentService.create(CURRENT_USER, reqWithProvider(200L)));
        assertEquals("FORBIDDEN", ex.getErrorCode().name());
        verify(agentMapper, never()).insert(any(AiAgent.class));
    }

    @Test
    void bindOwnedKbIsAllowed() {
        AiKnowledgeBase owned = new AiKnowledgeBase();
        owned.setId(101L);
        owned.setUserId(CURRENT_USER);
        when(knowledgeBaseMapper.selectById(101L)).thenReturn(owned);

        agentService.create(CURRENT_USER, reqWithKb(101L));
        verify(agentMapper).insert(any(AiAgent.class));
    }

    @Test
    void bindSystemProviderIsAllowed() {
        AiModelProvider system = new AiModelProvider();
        system.setId(201L);
        system.setUserId(FOREIGN_USER);
        system.setIsSystem(1);
        system.setEnabled(1);
        when(modelProviderMapper.selectById(201L)).thenReturn(system);

        agentService.create(CURRENT_USER, reqWithProvider(201L));
        verify(agentMapper).insert(any(AiAgent.class));
    }

    @Test
    void unknownKbAndProviderIdsAreAllowedThroughToRuntimeFiltering() {
        // Mocks unstubbed -> selectById returns null; unknown ids must not be rejected at bind time.
        agentService.create(CURRENT_USER, reqWithKb(404L));
        agentService.create(CURRENT_USER, reqWithProvider(405L));
        verify(agentMapper, org.mockito.Mockito.times(2)).insert(any(AiAgent.class));
    }

    @Test
    void updateRejectsForeignPrivateKbWithoutWriting() {
        AiAgent existing = new AiAgent();
        existing.setId(1L);
        existing.setUserId(CURRENT_USER);
        when(agentMapper.selectById(1L)).thenReturn(existing);
        when(knowledgeBaseMapper.selectById(100L)).thenReturn(foreignKb());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> agentService.update(CURRENT_USER, 1L, reqWithKb(100L)));
        assertEquals("FORBIDDEN", ex.getErrorCode().name());
        verify(agentMapper, never()).updateById(any(AiAgent.class));
    }
}
