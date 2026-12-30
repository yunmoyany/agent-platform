package com.agent.platform.redteam2;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.entity.AiAgentCheckpoint;
import com.agent.platform.mapper.AgentCheckpointMapper;
import com.agent.platform.service.AgentCheckpointService;
import com.agent.platform.service.HistoryService;
import com.agent.platform.tool.AgentTools;
import com.agent.platform.tool.ToolContextHolder;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * Red-team wave 2: checkpoint REST/restore security adversarial cases.
 *
 * <p>Covers cross-user IDOR on read/resume, one-shot CAS replay (serial + concurrent),
 * non-whitelisted tool rejection, and malformed state filter parameters.
 */
class CheckpointRedteamTest {

    private static final Long OWNER = 1001L;
    private static final Long ATTACKER = 1002L;

    @BeforeAll
    static void initMybatisPlusLambdaCache() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""),
                AiAgentCheckpoint.class);
    }

    private AgentCheckpointMapper mapper;
    private AgentTools agentTools;
    private HistoryService historyService;
    private AgentCheckpointService service;

    @BeforeEach
    void setUp() {
        mapper = mock(AgentCheckpointMapper.class);
        agentTools = mock(AgentTools.class);
        historyService = mock(HistoryService.class);
        service = new AgentCheckpointService(mapper, agentTools, historyService, new ObjectMapper(),
                24L, 200, true);
        ToolContextHolder.clear();
    }

    @AfterEach
    void tearDown() {
        ToolContextHolder.clear();
    }

    private AiAgentCheckpoint row(Long id, Long userId, String toolName, String state, String paramsJson) {
        AiAgentCheckpoint r = new AiAgentCheckpoint();
        r.setId(id);
        r.setUserId(userId);
        r.setSessionId(77L);
        r.setCheckpointKey("chk_" + id);
        r.setToolName(toolName);
        r.setParamsJson(paramsJson);
        r.setState(state);
        r.setExpireAt(LocalDateTime.now().plusHours(1));
        return r;
    }

    // ==================== Cross-user IDOR ====================

    @Test
    void crossUserGetMineMustNotLeakParamsJsonOrResultText() {
        // Attacker's query mapper returns another user's row (defense-in-depth: service must
        // re-verify ownership after fetch, not rely on the wrapper alone).
        AiAgentCheckpoint victim = row(1L, OWNER, "executeReadOnlySql",
                AgentCheckpointService.STATE_APPROVED_PENDING_RESUME, "{\"sql\":\"SELECT secret\"}");
        victim.setResultText("victim-only summary");
        when(mapper.selectOne(any())).thenReturn(victim);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.getMine(ATTACKER, "chk_1"));
        assertEquals(ErrorCode.NOT_FOUND, ex.getErrorCode());
        verifyNoInteractions(agentTools);
    }

    @Test
    void crossUserResumeMustNotExecuteVictimTool() {
        AiAgentCheckpoint victim = row(2L, OWNER, "executeReadOnlySql",
                AgentCheckpointService.STATE_APPROVED_PENDING_RESUME, "{\"sql\":\"SELECT 1\"}");
        when(mapper.selectOne(any())).thenReturn(victim);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.resumeApproved(ATTACKER, "chk_2"));
        assertEquals(ErrorCode.NOT_FOUND, ex.getErrorCode());
        verifyNoInteractions(agentTools);
        assertNull(ToolContextHolder.currentUserId(), "tenant must not be bound for rejected resume");
    }

    @Test
    void listMineQueryIsScopedToCurrentUserId() {
        when(mapper.selectList(any())).thenReturn(List.of());

        service.listMine(OWNER, null, 50);

        ArgumentCaptor<com.baomidou.mybatisplus.core.conditions.Wrapper<AiAgentCheckpoint>> captor =
                ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.Wrapper.class);
        verify(mapper).selectList(captor.capture());
        String segment = captor.getValue().getSqlSegment();
        assertTrue(segment.contains("user_id"), "list query must filter by tenant user_id: " + segment);
    }

    // ==================== One-shot CAS replay ====================

    @Test
    void duplicateResumeSecondAttemptConflictsAndToolRunsExactlyOnce() {
        AiAgentCheckpoint approved = row(3L, OWNER, "executeReadOnlySql",
                AgentCheckpointService.STATE_APPROVED_PENDING_RESUME, "{\"sql\":\"SELECT 1\"}");
        when(mapper.selectOne(any())).thenReturn(approved);
        AtomicInteger updateSeq = new AtomicInteger(0);
        // claim CAS = 1, RESUMED CAS = 1, any further claim CAS = 0
        when(mapper.update(any(), any())).thenAnswer(inv -> updateSeq.incrementAndGet() <= 2 ? 1 : 0);
        when(agentTools.executeReadOnlySql(anyString())).thenReturn("ok");

        Map<String, Object> first = service.resumeApproved(OWNER, "chk_3");
        assertEquals(AgentCheckpointService.STATE_RESUMED, first.get("state"));

        BusinessException second = assertThrows(BusinessException.class,
                () -> service.resumeApproved(OWNER, "chk_3"));
        assertEquals(ErrorCode.CONFLICT, second.getErrorCode());
        verify(agentTools, times(1)).executeReadOnlySql(anyString());
    }

    @Test
    void concurrentResumeRaceOnlyOneWinsAndToolRunsOnce() throws InterruptedException {
        AiAgentCheckpoint approved = row(4L, OWNER, "executeReadOnlySql",
                AgentCheckpointService.STATE_APPROVED_PENDING_RESUME, "{\"sql\":\"SELECT 1\"}");
        when(mapper.selectOne(any())).thenReturn(approved);
        // Simulate DB CAS: exactly one claim update succeeds, the other misses.
        AtomicInteger claimSuccess = new AtomicInteger(0);
        when(mapper.update(any(), any())).thenAnswer(inv -> claimSuccess.incrementAndGet() <= 1 ? 1 : 0);
        when(agentTools.executeReadOnlySql(anyString())).thenReturn("ok");

        int threads = 2;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicReference<Exception> firstError = new AtomicReference<>();
        AtomicInteger resumed = new AtomicInteger();

        List<Thread> workers = java.util.stream.IntStream.range(0, threads).mapToObj(i ->
                Thread.ofVirtual().unstarted(() -> {
                    ready.countDown();
                    try {
                        start.await();
                        Map<String, Object> r = service.resumeApproved(OWNER, "chk_4");
                        if (AgentCheckpointService.STATE_RESUMED.equals(r.get("state"))) {
                            resumed.incrementAndGet();
                        }
                    } catch (Exception e) {
                        firstError.set(e);
                    } finally {
                        ToolContextHolder.clear();
                    }
                })).toList();
        workers.forEach(Thread::start);
        assertTrue(ready.await(5, TimeUnit.SECONDS));
        start.countDown();
        for (Thread t : workers) {
            t.join(5000);
        }

        assertEquals(1, resumed.get(), "exactly one resume must win the CAS");
        verify(agentTools, times(1)).executeReadOnlySql(anyString());
    }

    // ==================== Non-whitelisted tool ====================

    @Test
    void nonWhitelistedToolRowIsRejectedWithoutTouchingToolBean() {
        // A DB row that bypassed creation-time whitelist (e.g. direct insert) must never be resumed
        // through the tool bean, even when state looks approved.
        AiAgentCheckpoint rogue = row(5L, OWNER, "dangerousWriteTool",
                AgentCheckpointService.STATE_APPROVED_PENDING_RESUME, "{\"action\":\"drop\"}");
        when(mapper.selectOne(any())).thenReturn(rogue);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.resumeApproved(OWNER, "chk_5"));
        assertEquals(ErrorCode.BAD_REQUEST, ex.getErrorCode());
        verifyNoInteractions(agentTools);
        assertNull(ToolContextHolder.currentUserId());
    }

    @Test
    void resumeTerminalStateCheckpointConflictsWithoutToolCall() {
        AiAgentCheckpoint resumed = row(6L, OWNER, "executeReadOnlySql",
                AgentCheckpointService.STATE_RESUMED, "{\"sql\":\"SELECT 1\"}");
        AiAgentCheckpoint rejected = row(7L, OWNER, "calculate",
                AgentCheckpointService.STATE_REJECTED, "{}");
        when(mapper.selectOne(any())).thenReturn(resumed, rejected);

        assertThrows(BusinessException.class, () -> service.resumeApproved(OWNER, "chk_6"));
        assertThrows(BusinessException.class, () -> service.resumeApproved(OWNER, "chk_7"));
        verifyNoInteractions(agentTools);
    }

    // ==================== Malformed state filter ====================

    @Test
    void malformedStateFilterDoesNotThrow500AndIsParameterized() {
        when(mapper.selectList(any())).thenReturn(List.of());

        // Injection-looking / oversized state strings must be bound as parameters, never spliced
        // into SQL; the query simply matches nothing.
        assertDoesNotThrow(() -> service.listMine(OWNER, "DROP TABLE ai_session; -- x", 100));
        assertDoesNotThrow(() -> service.listMine(OWNER, "A".repeat(5000), 100));

        ArgumentCaptor<com.baomidou.mybatisplus.core.conditions.Wrapper<AiAgentCheckpoint>> captor =
                ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.Wrapper.class);
        verify(mapper, times(2)).selectList(captor.capture());
        for (var w : captor.getAllValues()) {
            String segment = w.getSqlSegment();
            assertFalse(segment.contains("DROP TABLE"), "state filter must not be spliced as SQL: " + segment);
        }
    }
}
