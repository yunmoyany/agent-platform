package com.agent.platform.service;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.entity.AiApprovalRequest;
import com.agent.platform.mapper.ApprovalRequestMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;

/**
 * Human-in-the-Loop (HITL) Approval Coordinator for high-risk Agent tools.
 * Suspends the ReAct tool execution thread via CompletableFuture while the SSE stream delivers
 * an interactive Approve/Reject card to the frontend, and resumes immediately upon user decision.
 */
@Slf4j
@Service
public class HitlApprovalService {

    public static final int DEFAULT_TIMEOUT_SECONDS = 120;

    private final ApprovalRequestMapper approvalMapper;
    private final ConcurrentHashMap<String, PendingHolder> pending = new ConcurrentHashMap<>();

    public HitlApprovalService(ApprovalRequestMapper approvalMapper) {
        this.approvalMapper = approvalMapper;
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
        row.setToolParams(toolParams != null && toolParams.length() > 2000 ? toolParams.substring(0, 2000) : toolParams);
        row.setStatus("PENDING");
        approvalMapper.insert(row);

        pending.put(id, new PendingHolder(userId, new CompletableFuture<>()));
        log.info("HITL approval created: id={}, user={}, tool={}", id, userId, toolName);
        return id;
    }

    public ApprovalDecision awaitDecision(String approvalId, int timeoutSeconds) {
        PendingHolder holder = pending.get(approvalId);
        if (holder == null) {
            return new ApprovalDecision(false, "TIMEOUT", "审批会话已失效");
        }
        try {
            return holder.future.get(Math.max(5, timeoutSeconds), TimeUnit.SECONDS);
        } catch (TimeoutException te) {
            markTimedOut(approvalId);
            return new ApprovalDecision(false, "TIMEOUT", "审批超时（超过 " + timeoutSeconds + " 秒未确认）");
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            markTimedOut(approvalId);
            return new ApprovalDecision(false, "TIMEOUT", "审批被中断");
        } catch (Exception e) {
            return new ApprovalDecision(false, "REJECTED", e.getMessage());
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
        row.setStatus(finalStatus);
        row.setDecisionNote(note == null ? "" : note.trim());
        row.setDecidedTime(LocalDateTime.now());
        approvalMapper.updateById(row);

        // Complete without removing from `pending` so awaitDecision() always observes the completed
        // future even if decide() arrives before awaitDecision() starts; awaitDecision's finally cleans up.
        PendingHolder holder = pending.get(approvalId);
        if (holder != null) {
            holder.future.complete(new ApprovalDecision(approved, finalStatus, row.getDecisionNote()));
        }
        log.info("HITL approval decided: id={}, status={}", approvalId, finalStatus);
        return row;
    }

    public List<AiApprovalRequest> listRecent(Long userId) {
        return approvalMapper.selectList(
                Wrappers.<AiApprovalRequest>lambdaQuery()
                        .eq(AiApprovalRequest::getUserId, userId)
                        .orderByDesc(AiApprovalRequest::getCreatedTime)
                        .last("LIMIT 50"));
    }

    private void markTimedOut(String approvalId) {
        try {
            AiApprovalRequest patch = new AiApprovalRequest();
            patch.setId(approvalId);
            patch.setStatus("TIMEOUT");
            patch.setDecisionNote("等待人工审批超时");
            patch.setDecidedTime(LocalDateTime.now());
            approvalMapper.updateById(patch);
        } catch (Exception ignored) {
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
