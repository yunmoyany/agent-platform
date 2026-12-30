package com.agent.platform.service;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.entity.AiAgent;
import com.agent.platform.entity.AiMessage;
import com.agent.platform.entity.AiSession;
import com.agent.platform.mapper.AgentMapper;
import com.agent.platform.mapper.MessageMapper;
import com.agent.platform.mapper.SessionMapper;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.Message;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Fix coverage for P2-4 (assistant message ownership), P3-6 (atomic counter increment),
 * P3-7 (cache hit still excludes the current message), P3-8 (character budget / single-message truncation)
 * and P3-12 (createSession agentId ownership).
 */
class HistoryServiceFixTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @BeforeAll
    static void initMybatisPlusLambdaCache() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiMessage.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiSession.class);
    }

    @SuppressWarnings("unchecked")
    private HistoryService newService(SessionMapper sessionMapper, MessageMapper messageMapper,
                                      AgentMapper agentMapper, StringRedisTemplate redis) {
        return new HistoryService(sessionMapper, messageMapper, agentMapper, redis, objectMapper);
    }

    @Test
    void appendAssistantMessageRejectsForeignSession() {
        SessionMapper sessionMapper = mock(SessionMapper.class);
        MessageMapper messageMapper = mock(MessageMapper.class);
        AiSession owned = new AiSession();
        owned.setId(42L);
        owned.setUserId(1L);
        when(sessionMapper.selectById(42L)).thenReturn(owned);

        HistoryService service = newService(sessionMapper, messageMapper, mock(AgentMapper.class), null);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.appendAssistantMessage(2L, 42L, "reply", null, null, 1, 1, 10));
        assertEquals(ErrorCode.FORBIDDEN, ex.getErrorCode());
        verify(messageMapper, never()).insert(any(AiMessage.class));
    }

    @Test
    void appendUserMessageUsesAtomicCounterIncrement() {
        SessionMapper sessionMapper = mock(SessionMapper.class);
        MessageMapper messageMapper = mock(MessageMapper.class);
        AiSession owned = new AiSession();
        owned.setId(42L);
        owned.setUserId(1L);
        owned.setMessageCount(3);
        when(sessionMapper.selectById(42L)).thenReturn(owned);

        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);
        when(redis.opsForHash()).thenReturn(hashOps);

        HistoryService service = newService(sessionMapper, messageMapper, mock(AgentMapper.class), redis);
        service.appendUserMessage(1L, 42L, "hello", 10L, "auto");

        verify(sessionMapper).incrementMessageCount(42L);
        verify(sessionMapper).updateById(owned);
    }

    @Test
    @SuppressWarnings("unchecked")
    void cacheHitStillExcludesCurrentMessage() throws Exception {
        SessionMapper sessionMapper = mock(SessionMapper.class);
        MessageMapper messageMapper = mock(MessageMapper.class);
        AgentMapper agentMapper = mock(AgentMapper.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);
        when(redis.opsForHash()).thenReturn(hashOps);

        List<Map<String, String>> cached = List.of(
                Map.of("id", "1", "role", "user", "content", "old question"),
                Map.of("id", "5", "role", "user", "content", "current question"));
        when(hashOps.get("agent:ctx:session:9", "10")).thenReturn(objectMapper.writeValueAsString(cached));

        HistoryService service = newService(sessionMapper, messageMapper, agentMapper, redis);
        List<Message> history = service.buildHistory(9L, 10, 5L);

        assertEquals(1, history.size());
        assertEquals("old question", history.get(0).getText());
        verify(messageMapper, never()).selectList(any());
    }

    @Test
    void createSessionRejectsAgentNotOwnedAndNotBuiltin() {
        SessionMapper sessionMapper = mock(SessionMapper.class);
        MessageMapper messageMapper = mock(MessageMapper.class);
        AgentMapper agentMapper = mock(AgentMapper.class);
        AiAgent foreignAgent = new AiAgent();
        foreignAgent.setId(99L);
        foreignAgent.setUserId(3L);
        foreignAgent.setIsBuiltin(0);
        when(agentMapper.selectById(99L)).thenReturn(foreignAgent);

        HistoryService service = newService(sessionMapper, messageMapper, agentMapper, null);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.createSession(1L, 99L, null));
        assertEquals(ErrorCode.FORBIDDEN, ex.getErrorCode());
        verify(sessionMapper, never()).insert(any(AiSession.class));
    }

    @Test
    void createSessionAllowsOwnedAndBuiltinAgent() {
        SessionMapper sessionMapper = mock(SessionMapper.class);
        MessageMapper messageMapper = mock(MessageMapper.class);
        AgentMapper agentMapper = mock(AgentMapper.class);

        AiAgent owned = new AiAgent();
        owned.setId(11L);
        owned.setUserId(1L);
        owned.setIsBuiltin(0);
        AiAgent builtin = new AiAgent();
        builtin.setId(12L);
        builtin.setUserId(3L);
        builtin.setIsBuiltin(1);
        when(agentMapper.selectById(11L)).thenReturn(owned);
        when(agentMapper.selectById(12L)).thenReturn(builtin);
        when(sessionMapper.insert(any(AiSession.class))).thenReturn(1);

        HistoryService service = newService(sessionMapper, messageMapper, agentMapper, null);
        assertNotNull(service.createSession(1L, 11L, null));
        assertNotNull(service.createSession(1L, 12L, null));
        verify(sessionMapper, times(2)).insert(any(AiSession.class));
    }

    @Test
    void longSingleMessageIsSafelyTruncated() {
        SessionMapper sessionMapper = mock(SessionMapper.class);
        MessageMapper messageMapper = mock(MessageMapper.class);
        AiMessage longMsg = new AiMessage();
        longMsg.setId(1L);
        longMsg.setRole("user");
        StringBuilder sb = new StringBuilder();
        sb.append("x".repeat(2500));
        longMsg.setContent(sb.toString());
        when(messageMapper.selectList(any())).thenReturn(new ArrayList<>(List.of(longMsg)));

        HistoryService service = newService(sessionMapper, messageMapper, mock(AgentMapper.class), null);
        List<Message> history = service.buildHistory(7L, 10, null);

        assertEquals(1, history.size());
        assertTrue(history.get(0).getText().length() <= 2001,
                "single message must be capped, actual=" + history.get(0).getText().length());
    }
}
