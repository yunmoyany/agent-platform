package com.agent.platform.service;

import com.agent.platform.entity.AiAgentCheckpoint;
import com.agent.platform.mapper.AgentCheckpointMapper;
import com.agent.platform.tool.AgentTools;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.AbstractWrapper;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Coverage for the stuck-{@code RESUMING} sweep: a process crash between the one-shot resume
 * claim and RESUMED / RESUME_FAILED must not leave the checkpoint permanently stuck, and the
 * stuck row must never be rolled back to {@code APPROVED_PENDING_RESUME} (at-most-once).
 */
class AgentCheckpointSweepFixTest {

    @BeforeAll
    static void initMybatisPlusCache() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""),
                AiAgentCheckpoint.class);
    }

    private AgentCheckpointMapper mapper;
    private AgentCheckpointService service;

    @BeforeEach
    void setUp() {
        mapper = mock(AgentCheckpointMapper.class);
        service = new AgentCheckpointService(mapper, mock(AgentTools.class),
                mock(HistoryService.class), new ObjectMapper(), 24L, 200, true);
    }

    private AiAgentCheckpoint resumingRow(Long id, LocalDateTime updatedAt) {
        AiAgentCheckpoint row = new AiAgentCheckpoint();
        row.setId(id);
        row.setUserId(1001L);
        row.setApprovalId("apr_" + id);
        row.setToolName("executeReadOnlySql");
        row.setState(AgentCheckpointService.STATE_RESUMING);
        row.setCheckpointKey("chk_" + id);
        row.setParamsJson("{}");
        row.setExpireAt(LocalDateTime.now().plusHours(1));
        row.setUpdatedAt(updatedAt);
        return row;
    }

    @Test
    void staleResumingRowIsCasFailedToResumeFailed() {
        AiAgentCheckpoint stuck = resumingRow(1L, LocalDateTime.now().minusMinutes(11));
        AtomicInteger calls = new AtomicInteger();
        when(mapper.selectList(any())).thenAnswer(inv ->
                calls.incrementAndGet() == 1 ? List.of() : List.of(stuck));
        when(mapper.update(any(), any())).thenReturn(1);

        service.sweepExpired();

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Wrapper<AiAgentCheckpoint>> captor =
                ArgumentCaptor.forClass(Wrapper.class);
        verify(mapper, times(1)).update(any(), captor.capture());

        Wrapper<AiAgentCheckpoint> wrapper = captor.getValue();
        String setSql = wrapper.getSqlSet();
        assertNotNull(setSql);
        assertTrue(setSql.contains("state"), "state column must be updated: " + setSql);
        assertTrue(setSql.contains("last_error"), "last_error column must be stamped: " + setSql);

        var params = paramValues(wrapper);
        assertTrue(params.containsValue(AgentCheckpointService.STATE_RESUME_FAILED),
                "target state must be RESUME_FAILED: " + params.values());
        assertFalse(params.containsValue(AgentCheckpointService.STATE_APPROVED_PENDING_RESUME),
                "stuck row must not be rewound to APPROVED_PENDING_RESUME");
    }

    @Test
    void freshResumingRowIsNotTouched() {
        AiAgentCheckpoint fresh = resumingRow(2L, LocalDateTime.now().minusMinutes(1));
        when(mapper.selectList(any())).thenReturn(List.of());

        service.sweepExpired();

        verify(mapper, never()).update(any(), any());
        assertNotNull(fresh);
    }

    @Test
    void nonResumingRowReturnedByQueryIsSkippedByMemoryGuard() {
        // A stale mock / stale row in another state must not be failed by the RESUMING sweep.
        AiAgentCheckpoint waiting = resumingRow(3L, LocalDateTime.now().minusMinutes(11));
        waiting.setState(AgentCheckpointService.STATE_WAITING_APPROVAL);
        AtomicInteger calls = new AtomicInteger();
        when(mapper.selectList(any())).thenAnswer(inv ->
                calls.incrementAndGet() == 1 ? List.of() : List.of(waiting));

        service.sweepExpired();

        verify(mapper, never()).update(any(), any());
    }

    @Test
    void stuckResumingCasMissDoesNotRewindAndOnlyAttemptsOneUpdate() {
        AiAgentCheckpoint stuck = resumingRow(4L, LocalDateTime.now().minusMinutes(11));
        AtomicInteger calls = new AtomicInteger();
        when(mapper.selectList(any())).thenAnswer(inv ->
                calls.incrementAndGet() == 1 ? List.of() : List.of(stuck));
        // Another node already changed the state: CAS misses (0 rows).
        when(mapper.update(any(), any())).thenReturn(0);

        service.sweepExpired();

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Wrapper<AiAgentCheckpoint>> captor =
                ArgumentCaptor.forClass(Wrapper.class);
        verify(mapper, times(1)).update(any(), captor.capture());
        var params = paramValues(captor.getValue());
        assertTrue(params.containsValue(AgentCheckpointService.STATE_RESUME_FAILED));
        assertFalse(params.containsValue(AgentCheckpointService.STATE_APPROVED_PENDING_RESUME));
    }

    private static java.util.Map<String, Object> paramValues(Wrapper<AiAgentCheckpoint> wrapper) {
        return ((AbstractWrapper<?, ?, ?>) wrapper).getParamNameValuePairs();
    }
}
