package com.agent.platform.service;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.common.ToolParamMasker;
import com.agent.platform.entity.AiApprovalRequest;
import com.agent.platform.mapper.ApprovalRequestMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;

/**
 * Distributed Human-in-the-Loop (HITL) Approval Coordinator for high-risk Agent tools.
 *   - Suspends the ReAct tool execution thread via CompletableFuture while SSE delivers an approval card
 *   - Uses DB conditional update (CAS: WHERE id=? AND user_id=? AND status='PENDING') to prevent concurrent double-decisions
 *   - Broadcasts decision events over Redis Pub/Sub (`agent:hitl:resolved`) so multi-instance deployments
 *     wake up the exact node holding the suspended CompletableFuture (gracefully degrades locally if Redis is absent)
 *   - Reconciles against the DB on a short polling interval so a lost Pub/Sub message cannot keep the
 *     suspended thread waiting for the whole deadline; DB state is the single source of truth at the boundary.
 */
@Slf4j
@Service
public class HitlApprovalService {

    public static final int DEFAULT_TIMEOUT_SECONDS = 120;
    public static final String PUBSUB_CHANNEL = "agent:hitl:resolved";
    /** Polling granularity for the DB reconcile loop between wakeups. */
    private static final long RECONCILE_INTERVAL_MS = 2_000L;

    private final ApprovalRequestMapper approvalMapper;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final AgentCheckpointService checkpointService;
    private final ConcurrentHashMap<String, PendingHolder> pending = new ConcurrentHashMap<>();

    @Autowired
    public HitlApprovalService(ApprovalRequestMapper approvalMapper,
                               @Autowired(required = false) StringRedisTemplate redisTemplate,
                               ObjectMapper objectMapper,
                               AgentCheckpointService checkpointService) {
        this.approvalMapper = approvalMapper;
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.checkpointService = checkpointService;
    }

    /**
     * Legacy 3-arg seam for isolated unit tests; checkpoint integration is disabled
     * ({@code checkpointService} is null and every hook becomes a no-op).
     */
    public HitlApprovalService(ApprovalRequestMapper approvalMapper,
                               StringRedisTemplate redisTemplate,
                               ObjectMapper objectMapper) {
        this(approvalMapper, redisTemplate, objectMapper, null);
    }

    public String createPending(Long userId, Long sessionId, String traceId,
                                String toolName, String toolSource, String toolParams) {
        String id = "apr_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        AiApprovalRequest row = new AiApprovalRequest();
        row.setId(id);
        row.setUserId(userId);
        row.setSessionId(sessionId);
        row.setTraceId(traceId);
        row.setToolName(toolName);
        row.setToolSource(toolSource);
        // Approval rows are echo-only (listRecent / detail responses): persist a masked, code-point-safe
        // truncated copy so secrets never land in the audit table or leak through the approval UI.
        row.setToolParams(ToolParamMasker.maskAndTruncate(toolParams, 2000));
        row.setStatus("PENDING");
        // Register CompletableFuture BEFORE DB insert to establish happens-before ordering
        // and eliminate lost-wakeup races if decide() arrives immediately after the row is visible.
        pending.put(id, new PendingHolder(userId, new CompletableFuture<>()));
        try {
            approvalMapper.insert(row);
        } catch (RuntimeException ex) {
            pending.remove(id);
            throw ex;
        }
        // The checkpoint retains the ORIGINAL params: resumeApproved() replays the resumable tool by
        // parsing this JSON, so masking it here would break replay. Resumable tools are read-only
        // built-ins whose params carry no credentials (see AgentCheckpointService.RESUMABLE_TOOLS).
        safeCreateWaitingApproval(userId, sessionId, id, toolName, toolParams);
        log.info("HITL approval created: id={}, user={}, tool={}", id, userId, toolName);
        return id;
    }

    public ApprovalDecision awaitDecision(String approvalId, int timeoutSeconds) {
        PendingHolder holder = pending.get(approvalId);
        if (holder == null) {
            return new ApprovalDecision(false, "TIMEOUT", "审批会话已失效");
        }
        long deadlineMs = System.currentTimeMillis() + Math.max(5, timeoutSeconds) * 1000L;
        try {
            while (true) {
                long remaining = deadlineMs - System.currentTimeMillis();
                if (remaining <= 0) {
                    break;
                }
                try {
                    return finalizeDecision(approvalId, holder.future.get(Math.min(RECONCILE_INTERVAL_MS, remaining), TimeUnit.MILLISECONDS));
                } catch (TimeoutException te) {
                    // Wake-up signal was lost (multi-node / dropped Pub/Sub): reconcile against the DB.
                    ApprovalDecision dbDecision = readDecisionFromDb(approvalId);
                    if (dbDecision != null) {
                        holder.future.complete(dbDecision);
                        syncCheckpointToDbDecision(approvalId, dbDecision);
                        return finalizeDecision(approvalId, dbDecision);
                    }
                    if (System.currentTimeMillis() >= deadlineMs) {
                        break;
                    }
                }
            }
            boolean timedOutByUs = markTimedOut(approvalId);
            if (!timedOutByUs) {
                ApprovalDecision dbDecision = readDecisionFromDb(approvalId);
                if (dbDecision != null) {
                    syncCheckpointToDbDecision(approvalId, dbDecision);
                    return finalizeDecision(approvalId, dbDecision);
                }
            }
            return new ApprovalDecision(false, "TIMEOUT", "审批超时（超过 " + timeoutSeconds + " 秒未确认）");
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            boolean timedOutByUs = markTimedOut(approvalId);
            if (!timedOutByUs) {
                ApprovalDecision dbDecision = readDecisionFromDb(approvalId);
                if (dbDecision != null) {
                    return finalizeDecision(approvalId, dbDecision);
                }
            }
            return new ApprovalDecision(false, "TIMEOUT", "审批被中断");
        } catch (Exception e) {
            log.warn("Unexpected error while awaiting HITL approval {}: {}", approvalId, e.getMessage());
            return new ApprovalDecision(false, "REJECTED", "审批等待过程发生内部异常，已终止本次工具调用");
        } finally {
            pending.remove(approvalId);
        }
    }

    public AiApprovalRequest decide(Long userId, String approvalId, boolean approved, String note) {
        AiApprovalRequest row = approvalMapper.selectById(approvalId);
        if (row == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "审批单不存在");
        }
        if (!row.getUserId().equals(userId)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权操作他人的审批单");
        }
        if (!"PENDING".equals(row.getStatus())) {
            throw new BusinessException(ErrorCode.CONFLICT, "该审批单已处理: " + row.getStatus());
        }

        String finalStatus = approved ? "APPROVED" : "REJECTED";
        String cleanNote = note == null ? "" : note.trim();
        LocalDateTime decidedTime = LocalDateTime.now();

        // Atomic CAS: prevents concurrent approve/reject race or timeout overwrite
        int updated = approvalMapper.update(null,
                Wrappers.<AiApprovalRequest>lambdaUpdate()
                        .eq(AiApprovalRequest::getId, approvalId)
                        .eq(AiApprovalRequest::getUserId, userId)
                        .eq(AiApprovalRequest::getStatus, "PENDING")
                        .set(AiApprovalRequest::getStatus, finalStatus)
                        .set(AiApprovalRequest::getDecisionNote, cleanNote)
                        .set(AiApprovalRequest::getDecidedTime, decidedTime));
        if (updated == 0) {
            throw new BusinessException(ErrorCode.CONFLICT, "该审批单已被并发处理或已超时");
        }

        row.setStatus(finalStatus);
        row.setDecisionNote(cleanNote);
        row.setDecidedTime(decidedTime);

        ApprovalDecision decision = new ApprovalDecision(approved, finalStatus, cleanNote);
        // 1. Local fast-path wakeup (keeps entry in `pending` until awaitDecision's finally cleans up)
        completeLocal(approvalId, decision);
        // 2. Cross-instance Redis Pub/Sub broadcast for multi-replica deployments
        publishDecision(approvalId, decision);
        // 3. Persist the approval terminal state in the Agent checkpoint (non-blocking).
        safeOnApprovalResolved(approvalId, approved, cleanNote);

        log.info("HITL approval decided (CAS + PubSub): id={}, status={}", approvalId, finalStatus);
        return row;
    }

    /**
     * Redis Pub/Sub listener callback invoked on all backend instances when any node resolves an approval.
     */
    public void onPubSubMessage(String payload) {
        if (payload == null || payload.isBlank()) return;
        try {
            JsonNode n = objectMapper.readTree(payload);
            String approvalId = n.path("approvalId").asText("");
            if (approvalId.isBlank()) return;
            ApprovalDecision dbDecision = readDecisionFromDb(approvalId);
            if (dbDecision != null) {
                completeLocal(approvalId, dbDecision);
                syncCheckpointToDbDecision(approvalId, dbDecision);
            } else {
                log.debug("HITL Pub/Sub hint for {} ignored without terminal DB state; awaiting DB reconcile", approvalId);
            }
        } catch (Exception e) {
            log.warn("Failed to process HITL Pub/Sub message: {}", e.getMessage());
        }
    }

    public void cancelPending(String approvalId) {
        if (approvalId == null) return;
        // Commit DB CAS BEFORE completing local futures: never overwrite a just-committed APPROVED
        // decision with a local-only TIMEOUT and never expire an already-approved checkpoint.
        boolean timedOutByUs = markTimedOut(approvalId);
        ApprovalDecision outcome;
        if (timedOutByUs) {
            outcome = new ApprovalDecision(false, "TIMEOUT", "审批流提前中止");
        } else {
            ApprovalDecision dbDecision = readDecisionFromDb(approvalId);
            outcome = dbDecision != null ? dbDecision : new ApprovalDecision(false, "TIMEOUT", "审批流提前中止");
        }
        PendingHolder removed = pending.remove(approvalId);
        if (removed != null) {
            if (!removed.future.isDone()) {
                removed.future.complete(outcome);
            }
        } else {
            completeLocal(approvalId, outcome);
        }
    }

    public List<AiApprovalRequest> listRecent(Long userId) {
        return approvalMapper.selectList(
                Wrappers.<AiApprovalRequest>lambdaQuery()
                        .eq(AiApprovalRequest::getUserId, userId)
                        .orderByDesc(AiApprovalRequest::getCreatedTime)
                        .last("LIMIT 50"));
    }

    private void completeLocal(String approvalId, ApprovalDecision decision) {
        PendingHolder holder = pending.get(approvalId);
        if (holder != null) {
            holder.future.complete(decision);
        }
    }

    /**
     * Reads the latest DB status for an approval that is no longer PENDING and translates it to a
     * decision. Returns null when the row is still PENDING or the lookup itself failed (caller keeps waiting).
     */
    private ApprovalDecision readDecisionFromDb(String approvalId) {
        try {
            AiApprovalRequest row = approvalMapper.selectById(approvalId);
            if (row == null) return null;
            String status = row.getStatus();
            if (status == null || "PENDING".equals(status)) return null;
            boolean approved = "APPROVED".equals(status);
            String note = row.getDecisionNote() == null ? "" : row.getDecisionNote();
            return new ApprovalDecision(approved, status, note);
        } catch (Exception e) {
            log.debug("Reconcile approval {} against DB failed: {}", approvalId, e.getMessage());
            return null;
        }
    }

    private void publishDecision(String approvalId, ApprovalDecision decision) {
        if (redisTemplate == null) return;
        try {
            String msg = objectMapper.writeValueAsString(Map.of(
                    "approvalId", approvalId,
                    "approved", decision.isApproved(),
                    "status", decision.getStatus(),
                    "note", decision.getNote() == null ? "" : decision.getNote()
            ));
            redisTemplate.convertAndSend(PUBSUB_CHANNEL, msg);
        } catch (Exception e) {
            log.warn("HITL Pub/Sub broadcast skipped (local wakeup already applied): {}", e.getMessage());
        }
    }

    /**
     * Atomically marks a still-PENDING approval as TIMEOUT. Only when our CAS actually won
     * ({@code updated > 0}) do we expire the waiting checkpoint; if another thread/node already
     * decided (APPROVED / REJECTED / TIMEOUT), we leave both the approval row and checkpoint untouched.
     */
    private boolean markTimedOut(String approvalId) {
        try {
            int updated = approvalMapper.update(null,
                    Wrappers.<AiApprovalRequest>lambdaUpdate()
                            .eq(AiApprovalRequest::getId, approvalId)
                            .eq(AiApprovalRequest::getStatus, "PENDING")
                            .set(AiApprovalRequest::getStatus, "TIMEOUT")
                            .set(AiApprovalRequest::getDecisionNote, "等待人工审批超时")
                            .set(AiApprovalRequest::getDecidedTime, LocalDateTime.now()));
            if (updated > 0) {
                safeExpireIfStale(approvalId);
                return true;
            }
        } catch (Exception e) {
            log.debug("Mark approval {} timed out failed: {}", approvalId, e.getMessage());
        }
        return false;
    }

    /**
     * Before releasing an APPROVED decision to the live ReAct thread, atomically consume any resumable
     * checkpoint so manual resumeApproved() cannot execute the same approved tool a second time.
     */
    private ApprovalDecision finalizeDecision(String approvalId, ApprovalDecision decision) {
        if (decision == null || !decision.isApproved() || checkpointService == null) {
            return decision;
        }
        boolean ownedByLive;
        try {
            ownedByLive = checkpointService.claimLiveExecution(approvalId);
        } catch (Exception e) {
            log.warn("Checkpoint live-execution claim failed for {} (fail-open): {}", approvalId, e.getMessage());
            ownedByLive = true;
        }
        if (!ownedByLive) {
            return new ApprovalDecision(false, "ALREADY_HANDLED", "该审批已通过恢复流程处理，本次不再重复执行");
        }
        return decision;
    }

    // ==================== Checkpoint hooks (non-blocking) ====================

    private void safeCreateWaitingApproval(Long userId, Long sessionId, String approvalId,
                                           String toolName, String toolParams) {
        if (checkpointService == null) return;
        try {
            checkpointService.createWaitingApproval(userId, sessionId, approvalId, toolName, toolParams, null);
        } catch (Exception e) {
            log.warn("Checkpoint sync failed (non-blocking): {}", e.getMessage());
        }
    }

    private void safeOnApprovalResolved(String approvalId, boolean approved, String note) {
        if (checkpointService == null) return;
        try {
            checkpointService.onApprovalResolved(approvalId, approved, note);
        } catch (Exception e) {
            log.warn("Checkpoint sync failed (non-blocking): {}", e.getMessage());
        }
    }

    private void safeExpireIfStale(String approvalId) {
        if (checkpointService == null) return;
        try {
            checkpointService.expireIfStale(approvalId);
        } catch (Exception e) {
            log.warn("Checkpoint sync failed (non-blocking): {}", e.getMessage());
        }
    }

    /**
     * Aligns the persisted checkpoint with the terminal DB decision after a reconcile / Pub/Sub
     * wakeup. TIMEOUT rows are expired; APPROVED / REJECTED rows are pushed to their terminal state.
     */
    private void syncCheckpointToDbDecision(String approvalId, ApprovalDecision decision) {
        if (decision == null) return;
        if ("TIMEOUT".equals(decision.getStatus())) {
            safeExpireIfStale(approvalId);
        } else {
            safeOnApprovalResolved(approvalId, decision.isApproved(), decision.getNote());
        }
    }

    private record PendingHolder(Long userId, CompletableFuture<ApprovalDecision> future) {
    }

    @Data
    @AllArgsConstructor
    public static class ApprovalDecision {
        private boolean approved;
        private String status;
        private String note;
    }
}
