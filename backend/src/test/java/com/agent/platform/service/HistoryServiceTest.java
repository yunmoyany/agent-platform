package com.agent.platform.service;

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

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class HistoryServiceTest {

    @BeforeAll
    static void initMybatisPlusLambdaCache() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiMessage.class);
    }

    @SuppressWarnings("unchecked")
    @Test
    void evictCacheUsesDirectKeyDeleteInsteadOfRedisKeysScan() {
        SessionMapper sessionMapper = mock(SessionMapper.class);
        MessageMapper messageMapper = mock(MessageMapper.class);
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);
        when(redisTemplate.opsForHash()).thenReturn(hashOps);

        AiSession owned = new AiSession();
        owned.setId(42L);
        owned.setUserId(1L);
        owned.setMessageCount(0);
        when(sessionMapper.selectById(42L)).thenReturn(owned);

        HistoryService service = new HistoryService(sessionMapper, messageMapper, mock(AgentMapper.class), redisTemplate, new ObjectMapper());
        service.appendUserMessage(1L, 42L, "Explain RRF fusion", 10L, "deepseek-chat");

        verify(redisTemplate, never()).keys(anyString());
        verify(redisTemplate).delete("agent:ctx:session:42");
    }

    @SuppressWarnings("unchecked")
    @Test
    void buildHistoryReadsAndWritesRedisHashWhenExcludeIdAbsent() {
        SessionMapper sessionMapper = mock(SessionMapper.class);
        MessageMapper messageMapper = mock(MessageMapper.class);
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);
        when(redisTemplate.opsForHash()).thenReturn(hashOps);
        when(hashOps.get("agent:ctx:session:9", "10")).thenReturn(null);

        AiMessage m2 = new AiMessage();
        m2.setId(2L);
        m2.setRole("assistant");
        m2.setContent("Hi there");
        AiMessage m1 = new AiMessage();
        m1.setId(1L);
        m1.setRole("user");
        m1.setContent("Hello");
        // selectList returns DESC order; service reverses to chronological ASC
        when(messageMapper.selectList(any())).thenReturn(new ArrayList<>(List.of(m2, m1)));

        HistoryService service = new HistoryService(sessionMapper, messageMapper, mock(AgentMapper.class), redisTemplate, new ObjectMapper());
        List<Message> history = service.buildHistory(9L, 10, null);

        assertEquals(2, history.size());
        assertEquals("Hello", history.get(0).getText());
        assertEquals("Hi there", history.get(1).getText());
        verify(hashOps).put(eq("agent:ctx:session:9"), eq("10"), contains("Hello"));
        verify(redisTemplate).expire("agent:ctx:session:9", Duration.ofMinutes(30));
    }
}
