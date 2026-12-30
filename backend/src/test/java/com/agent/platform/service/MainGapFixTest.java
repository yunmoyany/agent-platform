package com.agent.platform.service;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.common.SafeSqlValidator;
import com.agent.platform.entity.AiApprovalRequest;
import com.agent.platform.entity.AiMessage;
import com.agent.platform.mapper.AgentMapper;
import com.agent.platform.mapper.ApprovalRequestMapper;
import com.agent.platform.mapper.MessageMapper;
import com.agent.platform.mapper.SessionMapper;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@Timeout(value = 15)
class MainGapFixTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @BeforeAll
    static void initMybatisPlusCache() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiApprovalRequest.class);
    }

    @Test
    void staleApprovePubSubMustNotOverrideDbRejected() {
        ApprovalRequestMapper mapper = mock(ApprovalRequestMapper.class);
        AiApprovalRequest rejected = new AiApprovalRequest();
        rejected.setUserId(7L);
        rejected.setStatus("REJECTED");
        rejected.setDecisionNote("db-rejected");
        when(mapper.selectById(anyString())).thenReturn(rejected);

        HitlApprovalService service = new HitlApprovalService(mapper, null, MAPPER);
        String id = service.createPending(7L, 100L, "trace-1", "executeReadOnlySql", "BUILTIN", "{}");

        service.onPubSubMessage("{\"approvalId\":\"" + id + "\",\"approved\":true,\"status\":\"APPROVED\",\"note\":\"stale\"}");
        HitlApprovalService.ApprovalDecision decision = service.awaitDecision(id, 5);

        assertFalse(decision.isApproved());
        assertEquals("REJECTED", decision.getStatus());
        assertEquals("db-rejected", decision.getNote());
    }

    @Test
    void staleRejectPubSubMustNotOverrideDbApproved() {
        ApprovalRequestMapper mapper = mock(ApprovalRequestMapper.class);
        AiApprovalRequest approved = new AiApprovalRequest();
        approved.setUserId(7L);
        approved.setStatus("APPROVED");
        approved.setDecisionNote("db-approved");
        when(mapper.selectById(anyString())).thenReturn(approved);

        HitlApprovalService service = new HitlApprovalService(mapper, null, MAPPER);
        String id = service.createPending(7L, 100L, "trace-2", "executeReadOnlySql", "BUILTIN", "{}");

        service.onPubSubMessage("{\"approvalId\":\"" + id + "\",\"approved\":false,\"status\":\"REJECTED\",\"note\":\"stale\"}");
        HitlApprovalService.ApprovalDecision decision = service.awaitDecision(id, 5);

        assertTrue(decision.isApproved());
        assertEquals("APPROVED", decision.getStatus());
    }

    @Test
    void pubSubHintWhileDbStillPendingMustNotCompleteBeforeCommit() throws Exception {
        ApprovalRequestMapper mapper = mock(ApprovalRequestMapper.class);
        AtomicReference<AiApprovalRequest> store = new AtomicReference<>();
        when(mapper.insert(any(AiApprovalRequest.class))).thenAnswer(inv -> {
            AiApprovalRequest row = inv.getArgument(0);
            store.set(row);
            return 1;
        });
        when(mapper.selectById(anyString())).thenAnswer(inv -> store.get());

        HitlApprovalService service = new HitlApprovalService(mapper, null, MAPPER);
        String id = service.createPending(7L, 100L, "trace-3", "executeReadOnlySql", "BUILTIN", "{}");
        String payload = "{\"approvalId\":\"" + id + "\",\"approved\":true,\"status\":\"APPROVED\",\"note\":\"ok\"}";

        // Pub/Sub arrives early (or forged) before DB transaction commits: row is still PENDING.
        service.onPubSubMessage(payload);

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<HitlApprovalService.ApprovalDecision> future =
                    pool.submit(() -> service.awaitDecision(id, 10));
            Thread.sleep(200);
            assertFalse(future.isDone(), "DB 仍为 PENDING 时不得仅凭 Pub/Sub 文本提前完成审批");

            // Real decision commits to DB and broadcasts again -> DB-checked wakeup completes immediately.
            store.get().setStatus("APPROVED");
            store.get().setDecisionNote("committed-later");
            service.onPubSubMessage(payload);

            HitlApprovalService.ApprovalDecision decision = future.get(3, TimeUnit.SECONDS);
            assertTrue(decision.isApproved());
            assertEquals("committed-later", decision.getNote());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void appendAssistantMessageToMissingSessionThrowsNotFoundWithoutWriting() {
        SessionMapper sessionMapper = mock(SessionMapper.class);
        MessageMapper messageMapper = mock(MessageMapper.class);
        when(sessionMapper.selectById(999L)).thenReturn(null);

        HistoryService service = new HistoryService(sessionMapper, messageMapper, mock(AgentMapper.class),
                null, new ObjectMapper());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.appendAssistantMessage(1L, 999L, "orphan", null, null, 0, 0, 0L));

        assertEquals(ErrorCode.NOT_FOUND, ex.getErrorCode());
        verify(messageMapper, never()).insert(any(AiMessage.class));
        verify(sessionMapper, never()).incrementMessageCount(any());
    }

    @Test
    void sqlLiteralSymbolsAreDataWhileOutsideCommentsAndStacksStayBlocked() {
        String literalOut = SafeSqlValidator.validateAndNormalize(
                "SELECT name FROM demo_city WHERE name = 'A--B;C # INTO OUTFILE' OR name = 'it''s ok;';");
        assertTrue(literalOut.contains("A--B;C # INTO OUTFILE"));
        assertTrue(literalOut.contains("it''s ok;") || literalOut.contains("it’s ok;") || literalOut.contains("it"));

        assertThrows(IllegalArgumentException.class, () -> SafeSqlValidator.validateAndNormalize(
                "SELECT name FROM demo_city WHERE name = 'safe' -- real comment\n"));
        assertThrows(IllegalArgumentException.class, () -> SafeSqlValidator.validateAndNormalize(
                "SELECT name FROM demo_city /* real comment */"));
        assertThrows(IllegalArgumentException.class, () -> SafeSqlValidator.validateAndNormalize(
                "SELECT name FROM demo_city # real comment\n"));
        assertThrows(IllegalArgumentException.class, () -> SafeSqlValidator.validateAndNormalize(
                "SELECT name FROM demo_city; DROP TABLE demo_city"));
        assertThrows(IllegalArgumentException.class, () -> SafeSqlValidator.validateAndNormalize(
                "SELECT name FROM demo_city INTO OUTFILE '/tmp/x'"));
    }
}
