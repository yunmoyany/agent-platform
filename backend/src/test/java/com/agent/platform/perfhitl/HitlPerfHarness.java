package com.agent.platform.perfhitl;

import com.agent.platform.entity.AiApprovalRequest;
import com.agent.platform.mapper.ApprovalRequestMapper;
import com.agent.platform.service.AgentCheckpointService;
import com.agent.platform.service.HitlApprovalService;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.lang.reflect.Field;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Shared in-memory harness for HITL concurrency / pressure tests.
 *
 * <p>Replaces the real MySQL mapper with a {@link ConcurrentHashMap} store that emulates the DB's
 * conditional CAS update ({@code WHERE id=? AND user_id=? AND status='PENDING'}) faithfully:
 * only a PENDING row may transition to a terminal state, exactly one competing writer wins,
 * and a late sweep / duplicate decision cannot overwrite an already terminal row. The
 * checkpoint service and Redis Pub/Sub are Mockito mocks carrying call counters so the tests can
 * assert the winning side fires each side effect exactly once.</p>
 *
 * <p>No Spring context, no real MySQL/Redis/Qdrant; all concurrency is exercised through the real
 * {@link HitlApprovalService} public methods.</p>
 */
final class HitlPerfHarness {

    private static final Pattern ID_EQ =
            Pattern.compile("\\bid\\s*=\\s*#\\{ew\\.paramNameValuePairs\\.(\\w+)\\}");
    private static final Pattern STATUS_EQ =
            Pattern.compile("\\bstatus\\s*=\\s*#\\{ew\\.paramNameValuePairs\\.(\\w+)\\}");

    final ConcurrentHashMap<String, AiApprovalRequest> store = new ConcurrentHashMap<>();
    /** Per-approval ordered terminal transitions, recorded by the CAS emulator. */
    final Map<String, List<String>> history = new ConcurrentHashMap<>();

    final AtomicInteger checkpointResolved = new AtomicInteger();
    final AtomicInteger checkpointWaiting = new AtomicInteger();
    final AtomicInteger checkpointExpired = new AtomicInteger();
    final AtomicInteger pubsubSent = new AtomicInteger();

    final ApprovalRequestMapper mapper;
    final AgentCheckpointService checkpoint;
    final StringRedisTemplate redis;
    final HitlApprovalService service;

    private HitlPerfHarness() {
        mapper = mock(ApprovalRequestMapper.class);
        checkpoint = mock(AgentCheckpointService.class);
        redis = mock(StringRedisTemplate.class);

        when(mapper.insert(any(AiApprovalRequest.class))).thenAnswer(inv -> {
            AiApprovalRequest row = inv.getArgument(0);
            if (row.getCreatedTime() == null) {
                row.setCreatedTime(LocalDateTime.now());
            }
            store.put(row.getId(), row);
            return 1;
        });
        when(mapper.selectById(anyString())).thenAnswer(inv -> store.get(inv.getArgument(0)));
        when(mapper.update(any(), any())).thenAnswer(inv -> {
            Wrapper<AiApprovalRequest> wrapper = inv.getArgument(1);
            String id = extractId(wrapper);
            String target = extractTargetStatus(wrapper);
            AiApprovalRequest row = store.get(id);
            if (row == null || target == null) {
                return 0;
            }
            synchronized (row) {
                if (!"PENDING".equals(row.getStatus())) {
                    return 0; // already terminal: CAS loses, must not overwrite
                }
                row.setStatus(target);
                history.computeIfAbsent(id, k -> new ArrayList<>()).add(target);
                return 1;
            }
        });

        when(checkpoint.onApprovalResolved(anyString(), anyBoolean(), anyString()))
                .thenAnswer(inv -> {
                    checkpointResolved.incrementAndGet();
                    return null;
                });
        doAnswer(inv -> {
            checkpointExpired.incrementAndGet();
            return null;
        }).when(checkpoint).expireIfStale(anyString());
        when(checkpoint.createWaitingApproval(any(), any(), anyString(), anyString(), anyString(), any()))
                .thenAnswer(inv -> {
                    checkpointWaiting.incrementAndGet();
                    return null;
                });

        when(redis.convertAndSend(anyString(), anyString())).thenAnswer(inv -> {
            pubsubSent.incrementAndGet();
            return 1L;
        });

        service = new HitlApprovalService(mapper, redis, new ObjectMapper(), checkpoint);
    }

    static HitlPerfHarness create() {
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiApprovalRequest.class);
        return new HitlPerfHarness();
    }

    /** Creates a PENDING approval owned by the fixed test user 7L and returns its id. */
    String newPending(String traceId) {
        return service.createPending(7L, 100L, traceId, "executeReadOnlySql", "BUILTIN", "{}");
    }

    /** Reflective size of the service's internal pending Future holder map (leak check). */
    int pendingHolderCount() throws Exception {
        Field field = HitlApprovalService.class.getDeclaredField("pending");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, ?> pending = (Map<String, ?>) field.get(service);
        return pending == null ? 0 : pending.size();
    }

    private static String extractId(Wrapper<AiApprovalRequest> wrapper) {
        LambdaUpdateWrapper<?> w = (LambdaUpdateWrapper<?>) wrapper;
        String segment = w.getSqlSegment();
        Matcher m = ID_EQ.matcher(segment == null ? "" : segment);
        if (m.find()) {
            Object v = w.getParamNameValuePairs().get(m.group(1));
            return v == null ? null : v.toString();
        }
        return null;
    }

    private static String extractTargetStatus(Wrapper<AiApprovalRequest> wrapper) {
        LambdaUpdateWrapper<?> w = (LambdaUpdateWrapper<?>) wrapper;
        String sqlSet = w.getSqlSet();
        Matcher m = STATUS_EQ.matcher(sqlSet == null ? "" : sqlSet);
        if (m.find()) {
            Object v = w.getParamNameValuePairs().get(m.group(1));
            return v == null ? null : v.toString();
        }
        return null;
    }
}
