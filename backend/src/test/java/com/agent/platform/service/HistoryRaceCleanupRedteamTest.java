package com.agent.platform.service;

import com.agent.platform.common.BusinessException;
import com.agent.platform.entity.AiMessage;
import com.agent.platform.entity.AiSession;
import com.agent.platform.mapper.AgentMapper;
import com.agent.platform.mapper.MessageMapper;
import com.agent.platform.mapper.SessionMapper;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Wave C red-team: history write-path races and session deletion ownership/cleanup.
 *
 * <p>Covers:
 * <ul>
 *   <li>Concurrent turns must not let a stale {@code message_count} carried by the read-modify-write
 *       {@code updateById} clobber the atomic counter increment (lost update).</li>
 *   <li>Cache-aside stale fill: a reader that missed the cache, queried the DB, and is then
 *       preempted while a concurrent writer inserts a message and evicts the cache must not push
 *       its older snapshot back into the cache after the eviction.</li>
 *   <li>Delete session is owner-scoped; foreign session must not touch messages/session rows;
 *       owned deletion cascades messages and evicts the history cache.</li>
 * </ul>
 *
 * <p>All persistence is mocked; interleaving is driven by explicit latches/barriers, no real MySQL/Redis.</p>
 */
@Timeout(value = 20)
class HistoryRaceCleanupRedteamTest {

    @BeforeAll
    static void initMybatisPlusCache() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiMessage.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiSession.class);
    }

    private HistoryService newService(SessionMapper sm, MessageMapper mm, AgentMapper am, StringRedisTemplate redis) {
        return new HistoryService(sm, mm, am, redis, new ObjectMapper());
    }

    private static AiSession ownedSession(long id, long userId) {
        AiSession s = new AiSession();
        s.setId(id);
        s.setUserId(userId);
        s.setMessageCount(3);
        return s;
    }

    // ---------- 1. Concurrent turns: stale message_count must not be written back ----------

    @Test
    @SuppressWarnings("unchecked")
    void concurrentTurnsDoNotClobberCounterViaStaleUpdateById() throws Exception {
        SessionMapper sessionMapper = mock(SessionMapper.class);
        MessageMapper messageMapper = mock(MessageMapper.class);
        when(sessionMapper.selectById(42L)).thenReturn(ownedSession(42L, 1L));
        when(messageMapper.insert(any(AiMessage.class))).thenReturn(1);

        HistoryService service = newService(sessionMapper, messageMapper, mock(AgentMapper.class),
                mock(StringRedisTemplate.class));

        int threads = 8;
        CyclicBarrier barrier = new CyclicBarrier(threads);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                final int idx = i;
                futures.add(pool.submit(() -> {
                    barrier.await();
                    service.appendUserMessage(1L, 42L, "concurrent turn " + idx, null, "auto");
                    return null;
                }));
            }
            for (Future<?> f : futures) {
                f.get(10, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        // The atomic SQL increment is the only counter write; updateById must not carry the stale
        // read snapshot's message_count back into the UPDATE.
        verify(sessionMapper, times(threads)).incrementMessageCount(42L);
        org.mockito.ArgumentCaptor<AiSession> captor = org.mockito.ArgumentCaptor.forClass(AiSession.class);
        verify(sessionMapper, times(threads)).updateById(captor.capture());
        for (AiSession row : captor.getAllValues()) {
            assertNull(row.getMessageCount(),
                    "stale message_count must not be persisted by updateById (lost-update race)");
        }
    }

    // ---------- 2. Cache-aside: stale snapshot must not be written back after concurrent evict ----------

    @Test
    @SuppressWarnings("unchecked")
    void staleHistorySnapshotIsNotPushedBackAfterConcurrentEvict() throws Exception {
        SessionMapper sessionMapper = mock(SessionMapper.class);
        MessageMapper messageMapper = mock(MessageMapper.class);
        AgentMapper agentMapper = mock(AgentMapper.class);
        when(sessionMapper.selectById(9L)).thenReturn(ownedSession(9L, 1L));

        // Fake Redis hash: field = limit, value = JSON snapshot.
        Map<Object, Object> hashStore = new HashMap<>();
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);
        when(redis.opsForHash()).thenReturn(hashOps);
        when(hashOps.get(anyString(), anyString())).thenAnswer(inv -> hashStore.get(inv.getArgument(1)));
        doAnswer(inv -> {
            hashStore.put(inv.getArgument(1), inv.getArgument(2));
            return null;
        }).when(hashOps).put(anyString(), anyString(), any());
        doAnswer(inv -> {
            hashStore.clear();
            return null;
        }).when(redis).delete(anyString());

        // Fake value-ops for the per-session cache generation (epoch) counter.
        Map<Object, Object> valueStore = new HashMap<>();
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valueOps);
        when(valueOps.get(anyString())).thenAnswer(inv -> valueStore.get(inv.getArgument(0)));
        when(valueOps.increment(anyString())).thenAnswer(inv -> {
            String key = inv.getArgument(0);
            long cur = valueStore.containsKey(key) ? Long.parseLong((String) valueStore.get(key)) : 0L;
            long next = cur + 1;
            valueStore.put(key, String.valueOf(next));
            return next;
        });

        List<AiMessage> oldRows = new ArrayList<>();
        for (long i = 1; i <= 7; i++) {
            AiMessage m = new AiMessage();
            m.setId(i);
            m.setRole(i % 2 == 0 ? "assistant" : "user");
            m.setContent("old-" + i);
            oldRows.add(m);
        }

        CountDownLatch dbQueried = new CountDownLatch(1);
        CountDownLatch releaseFill = new CountDownLatch(1);
        when(messageMapper.selectList(any())).thenAnswer(inv -> {
            dbQueried.countDown();
            releaseFill.await();
            return oldRows;
        });
        when(messageMapper.insert(any(AiMessage.class))).thenReturn(1);

        HistoryService service = newService(sessionMapper, messageMapper, agentMapper, redis);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            // Reader A: misses cache, queries DB, blocks before writing the snapshot back.
            Future<?> reader = pool.submit(() -> service.buildHistory(9L, 10, null));

            assertTrue(dbQueried.await(5, TimeUnit.SECONDS), "reader should have reached DB query");

            // Writer B: inserts a fresh message and evicts the history cache.
            service.appendUserMessage(1L, 9L, "fresh question", null, "auto");

            releaseFill.countDown();
            reader.get(10, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        // The stale 7-row snapshot must NOT have been resurrected after the eviction.
        assertFalse(hashStore.containsKey("10"),
                "stale history snapshot was pushed back into the cache after concurrent eviction");
        verify(messageMapper, times(1)).selectList(any());
    }

    // ---------- 3. Delete session: owner scope + cascade cleanup ----------

    @Test
    void deleteForeignSessionRejectedWithoutTouchingRows() {
        SessionMapper sessionMapper = mock(SessionMapper.class);
        MessageMapper messageMapper = mock(MessageMapper.class);
        when(sessionMapper.selectById(42L)).thenReturn(ownedSession(42L, 2L)); // belongs to user 2

        HistoryService service = newService(sessionMapper, messageMapper, mock(AgentMapper.class),
                mock(StringRedisTemplate.class));

        assertThrows(BusinessException.class, () -> service.deleteSession(1L, 42L));
        verify(messageMapper, never()).delete(any(Wrapper.class));
        verify(sessionMapper, never()).deleteById(anyLong());
    }

    @Test
    @SuppressWarnings("unchecked")
    void deleteOwnedSessionCascadesMessagesAndEvictsHistoryCache() {
        SessionMapper sessionMapper = mock(SessionMapper.class);
        MessageMapper messageMapper = mock(MessageMapper.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(sessionMapper.selectById(42L)).thenReturn(ownedSession(42L, 1L));
        when(messageMapper.delete(any(Wrapper.class))).thenReturn(3);
        when(sessionMapper.deleteById(42L)).thenReturn(1);

        HistoryService service = newService(sessionMapper, messageMapper, mock(AgentMapper.class), redis);
        service.deleteSession(1L, 42L);

        // Messages deleted scoped to this session only.
        org.mockito.ArgumentCaptor<Wrapper<AiMessage>> captor = org.mockito.ArgumentCaptor.forClass(Wrapper.class);
        verify(messageMapper).delete(captor.capture());
        String segment = captor.getValue().getSqlSegment();
        assertTrue(segment.contains("session_id"), "message deletion must be scoped by session_id: " + segment);

        verify(sessionMapper).deleteById(42L);
        verify(redis).delete("agent:ctx:session:42");
    }
}
