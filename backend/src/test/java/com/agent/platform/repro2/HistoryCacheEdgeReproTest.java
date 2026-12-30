package com.agent.platform.repro2;

import com.agent.platform.entity.AiMessage;
import com.agent.platform.mapper.AgentMapper;
import com.agent.platform.mapper.MessageMapper;
import com.agent.platform.mapper.SessionMapper;
import com.agent.platform.service.HistoryService;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.ai.chat.messages.Message;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * HistoryService 缓存窗口一致性边界测试。
 *
 * <p>缓存结构：Redis Hash，field = limit（窗口大小），value = 该窗口消息快照 JSON。</p>
 * <ul>
 *   <li>真实缺陷候选：缓存 key 只含 sessionId + limit，不含 excludeMessageId；先以“排除当前消息”的
 *       快照写入后，后续不带 excludeId 的读取会命中该被裁剪的快照，导致更早/更新消息被静默丢掉。</li>
 *   <li>防回归：不同 limit 各自独立缓存字段；缓存命中时 excludeId 自身及 ≥ excludeId 的消息不得进上下文。</li>
 * </ul>
 *
 * <p>用 HashMap 模拟 HashOperations 的 get/put 行为，复刻真实 Redis Hash 的字段隔离语义。</p>
 */
@Timeout(value = 20)
class HistoryCacheEdgeReproTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @BeforeAll
    static void initMybatisPlusLambdaCache() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiMessage.class);
    }

    /** 用 HashMap 复刻 Redis Hash：field -> JSON 快照。 */
    private static class FakeHashCache {
        final Map<Object, Object> store = new HashMap<>();
    }

    private HistoryService newService(MessageMapper messageMapper, StringRedisTemplate redis, FakeHashCache cache) {
        SessionMapper sessionMapper = mock(SessionMapper.class);
        AgentMapper agentMapper = mock(AgentMapper.class);
        if (redis != null) {
            HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);
            when(redis.opsForHash()).thenReturn(hashOps);
            when(hashOps.get(anyString(), anyString())).thenAnswer(inv -> cache.store.get(inv.getArgument(1)));
            doAnswer(inv -> {
                cache.store.put(inv.getArgument(1), inv.getArgument(2));
                return null;
            }).when(hashOps).put(anyString(), anyString(), any());
        }
        return new HistoryService(sessionMapper, messageMapper, agentMapper, redis, objectMapper);
    }

    private static List<AiMessage> rows(int from, int to) {
        List<AiMessage> rows = new ArrayList<>();
        for (int i = from; i <= to; i++) {
            AiMessage m = new AiMessage();
            m.setId((long) i);
            m.setRole(i % 2 == 0 ? "assistant" : "user");
            m.setContent("m" + i);
            rows.add(m);
        }
        return rows;
    }

    private static Map<String, String> entry(long id, String content) {
        Map<String, String> e = new HashMap<>();
        e.put("id", String.valueOf(id));
        e.put("role", id % 2 == 0 ? "assistant" : "user");
        e.put("content", content);
        return e;
    }

    /**
     * 候选缺陷：带 excludeId=8 的调用先把裁剪后的快照（仅 id<8）写进 limit=50 的缓存字段；
     * 随后不带 excludeId 的同窗口读取命中该快照，本该取到全部 10 条，实际只剩被裁剪的 7 条。
     * 正确行为：排除快照不得被非排除读取复用（缓存 key 应纳入 excludeId，或命中后按 DB/未裁剪快照重建）。
     */
    @Test
    @DisplayName("缓存污染: 排除裁剪快照不得被后续非排除读取复用")
    void excludedSnapshotMustNotBeReusedByNonExcludedRead() throws Exception {
        MessageMapper messageMapper = mock(MessageMapper.class);
        // 第一次（excludeId=8）DB 侧只返回 id<8 的 7 条；第二次（不排除）应返回全部 10 条
        when(messageMapper.selectList(any())).thenReturn(rows(1, 7), rows(1, 10));
        FakeHashCache cache = new FakeHashCache();
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        HistoryService service = newService(messageMapper, redis, cache);

        service.buildHistory(7L, 50, 8L);
        List<Message> second = service.buildHistory(7L, 50, null);

        assertEquals(10, second.size(),
                "非排除读取不得复用排除裁剪快照，丢失 id>=8 的消息");
        verify(messageMapper, times(2)).selectList(any());
    }

    /**
     * 防回归：limit=5 与 limit=50 是 Hash 中不同字段，小窗口写入不得污染大窗口读取。
     */
    @Test
    @DisplayName("隔离: 不同 limit 使用独立缓存字段，小窗口不污染大窗口")
    void differentLimitsKeepSeparateCacheFields() {
        MessageMapper messageMapper = mock(MessageMapper.class);
        when(messageMapper.selectList(any())).thenReturn(rows(1, 10), rows(1, 10));
        FakeHashCache cache = new FakeHashCache();
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        HistoryService service = newService(messageMapper, redis, cache);

        service.buildHistory(7L, 5, null);
        List<Message> largeWindow = service.buildHistory(7L, 50, null);

        assertEquals(10, largeWindow.size());
        verify(messageMapper, times(2)).selectList(any());
    }

    /**
     * 防回归：缓存命中时，excludeMessageId 自身及 id ≥ excludeId 的消息都不得进入模型上下文。
     */
    @Test
    @DisplayName("排除: 缓存命中时剔除自身与更晚消息")
    void cacheHitExcludesSelfAndLaterMessages() throws Exception {
        MessageMapper messageMapper = mock(MessageMapper.class);
        FakeHashCache cache = new FakeHashCache();
        List<Map<String, String>> cached = List.of(entry(1, "m1"), entry(5, "m5"), entry(8, "m8"));
        cache.store.put("10", objectMapper.writeValueAsString(cached));
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        HistoryService service = newService(messageMapper, redis, cache);

        List<Message> history = service.buildHistory(7L, 10, 5L);

        assertEquals(1, history.size());
        assertEquals("m1", history.get(0).getText());
        verify(messageMapper, never()).selectList(any());
    }
}
