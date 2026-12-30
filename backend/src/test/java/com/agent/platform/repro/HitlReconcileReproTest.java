package com.agent.platform.repro;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.entity.AiApprovalRequest;
import com.agent.platform.mapper.ApprovalRequestMapper;
import com.agent.platform.service.HitlApprovalService;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * 对抗性回归测试：HITL 审批协调器（HitlApprovalService）的跨节点唤醒与状态裁决契约。
 *
 * <p>对应审计报告：</p>
 * <ul>
 *   <li>backend-core.md P1-2 / security-data 同源问题：跨节点决策只依赖 Redis Pub/Sub 单次投递，
 *       发布丢失或未到达时挂起线程只能等满超时；缺少 DB 状态对账兜底。</li>
 *   <li>backend-core.md P3-11 / P1-2：Pub/Sub 消息完成本地 future 前应回查 DB 最新状态，
 *       陈旧/乱序消息不得把线程唤醒成与 DB 不一致的决策。</li>
 *   <li>backend-core.md P1-1：取消挂起审批必须能被主动唤醒（cancelPending 快唤醒基线已有，锁定防回退）。</li>
 * </ul>
 *
 * <p>黑盒观测点：全部走公开方法 createPending / awaitDecision / onPubSubMessage / cancelPending / decide，
 * mapper 用 Mockito 模拟 DB。时间断言留出余量，任何基线死等超时都会被 @Timeout 与 elapsed 断言捕获。</p>
 */
@Timeout(value = 20)
class HitlReconcileReproTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @BeforeAll
    static void initMybatisPlusCache() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""),
                AiApprovalRequest.class);
    }

    /**
     * P1-2：决策已在另一节点落库为 APPROVED（DB 已变），但本地 holder 未被唤醒、Pub/Sub 消息也未到达。
     * 正确行为：等待线程应通过 DB 对账在明显短于完整超时的时间内拿到 approved=true。
     * 复现条件：基线 awaitDecision 只等本地 CompletableFuture / Pub/Sub，不回查 DB，
     * 只能等满 10 秒超时返回 TIMEOUT。
     */
    @Test
    @DisplayName("P1-2: DB 已 APPROVED 时未收到 Pub/Sub 也应快速对账返回")
    void shouldReconcileApprovedDecisionFromDbWhenPubsubMissing() throws Exception {
        ApprovalRequestMapper mapper = mock(ApprovalRequestMapper.class);
        when(mapper.insert(any(AiApprovalRequest.class))).thenReturn(1);
        when(mapper.update(isNull(), any())).thenReturn(1);

        // 模拟另一节点已把审批单 CAS 更新为 APPROVED（DB 最新状态）
        AiApprovalRequest approvedRow = new AiApprovalRequest();
        approvedRow.setUserId(7L);
        approvedRow.setStatus("APPROVED");
        when(mapper.selectById(anyString())).thenReturn(approvedRow);

        HitlApprovalService service = new HitlApprovalService(mapper, null, MAPPER);
        String approvalId = service.createPending(7L, 100L, "trace-reconcile",
                "executeReadOnlySql", "BUILTIN", "{}");

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            long t0 = System.currentTimeMillis();
            Future<HitlApprovalService.ApprovalDecision> future =
                    pool.submit(() -> service.awaitDecision(approvalId, 10));
            HitlApprovalService.ApprovalDecision decision = future.get(15, TimeUnit.SECONDS);
            long elapsedMs = System.currentTimeMillis() - t0;

            assertTrue(decision.isApproved(), "DB 已 APPROVED，决策必须为 approved=true，实际: " + decision.getStatus());
            assertEquals("APPROVED", decision.getStatus());
            assertTrue(elapsedMs < 4000, "应在 DB 对账后快速返回，不应等满超时，耗时 ms=" + elapsedMs);
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * P3-11 / P1-2：收到一条声称 APPROVED 的陈旧 Pub/Sub 消息，但 DB 实际状态为 REJECTED。
     * 正确行为：future 不得被陈旧消息完成成 approved=true；最终决策必须与 DB 一致（REJECTED），
     * 或在对账前继续挂起（超时收尾也不得产出 approved=true）。
     */
    @Test
    @DisplayName("P3-11: DB 为 REJECTED 时陈旧的 APPROVED Pub/Sub 消息不得唤醒为通过")
    void stalePubsubMessageMustNotOverrideDbRejected() throws Exception {
        ApprovalRequestMapper mapper = mock(ApprovalRequestMapper.class);
        when(mapper.insert(any(AiApprovalRequest.class))).thenReturn(1);
        when(mapper.update(isNull(), any())).thenReturn(1);

        AiApprovalRequest rejectedRow = new AiApprovalRequest();
        rejectedRow.setUserId(7L);
        rejectedRow.setStatus("REJECTED");
        when(mapper.selectById(anyString())).thenReturn(rejectedRow);

        HitlApprovalService service = new HitlApprovalService(mapper, null, MAPPER);
        String approvalId = service.createPending(7L, 100L, "trace-stale",
                "executeReadOnlySql", "BUILTIN", "{}");

        // 乱序/重投的陈旧广播：声称已通过
        String stalePayload = "{\"approvalId\":\"" + approvalId + "\"," +
                "\"approved\":true,\"status\":\"APPROVED\",\"note\":\"stale broadcast\"}";
        service.onPubSubMessage(stalePayload);

        HitlApprovalService.ApprovalDecision decision = service.awaitDecision(approvalId, 5);
        assertFalse(decision.isApproved(), "DB 为 REJECTED，陈旧消息不得把决策唤醒成 approved=true: " + decision.getStatus());
    }

    /**
     * P1-1：主动 cancelPending 必须立刻释放挂起的等待线程，决策为非 approved（审批流提前中止），
     * 不应阻塞到完整超时。基线已有该快唤醒路径，这里作为防回退回归锁定。
     */
    @Test
    @DisplayName("P1-1: cancelPending 必须快速唤醒挂起线程")
    void cancelPendingWakesSuspendedThreadPromptly() throws Exception {
        ApprovalRequestMapper mapper = mock(ApprovalRequestMapper.class);
        when(mapper.insert(any(AiApprovalRequest.class))).thenReturn(1);
        when(mapper.update(isNull(), any())).thenReturn(1);

        HitlApprovalService service = new HitlApprovalService(mapper, null, MAPPER);
        String approvalId = service.createPending(7L, 100L, "trace-cancel",
                "executeReadOnlySql", "BUILTIN", "{}");

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<HitlApprovalService.ApprovalDecision> future =
                    pool.submit(() -> service.awaitDecision(approvalId, 10));
            Thread.sleep(50);
            service.cancelPending(approvalId);
            HitlApprovalService.ApprovalDecision decision = future.get(2, TimeUnit.SECONDS);
            assertFalse(decision.isApproved(), "取消中止的审批不得为 approved");
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * 纵深归属：非审批单所属用户调用 decide 必须 FORBIDDEN（基线已有，锁定防回退）。
     */
    @Test
    @DisplayName("纵深: 他人审批单不可决策")
    void nonOwnerCannotDecide() {
        ApprovalRequestMapper mapper = mock(ApprovalRequestMapper.class);
        AiApprovalRequest row = new AiApprovalRequest();
        row.setId("apr_owner_1");
        row.setUserId(7L);
        row.setStatus("PENDING");
        when(mapper.selectById("apr_owner_1")).thenReturn(row);

        HitlApprovalService service = new HitlApprovalService(mapper, null, MAPPER);
        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.decide(9L, "apr_owner_1", true, "hijack"));
        assertEquals(ErrorCode.FORBIDDEN, ex.getErrorCode());
    }
}
