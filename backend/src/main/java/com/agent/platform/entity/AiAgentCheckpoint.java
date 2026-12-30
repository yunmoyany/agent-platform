package com.agent.platform.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * Persisted Agent Checkpoint: a suspended HITL-gated tool call that can be
 * resumed later (after a process / SSE thread restart) once approved.
 *
 * <p>State machine (all transitions are explicit CAS edges enforced in
 * {@code AgentCheckpointService}):
 * <pre>
 * WAITING_APPROVAL ──approved──▶ APPROVED_PENDING_RESUME ──resume CAS──▶ RESUMING ──▶ RESUMED
 *        │                              │                                   └──▶ RESUME_FAILED
 *        ├──rejected──▶ REJECTED        └──timeout──▶ EXPIRED
 *        └──timeout──▶ EXPIRED
 * </pre>
 */
@Data
@TableName("ai_agent_checkpoint")
public class AiAgentCheckpoint {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** Public resume key, e.g. {@code chk_} + 24-char UUID short. */
    private String checkpointKey;

    private Long userId;

    private Long sessionId;

    /** Associated HITL approval request id (nullable, one checkpoint per approval). */
    private String approvalId;

    private String toolName;

    /** Tool input parameter snapshot (JSON object; tool args only, never API keys). */
    private String paramsJson;

    /** One of the {@code STATE_*} constants in {@code AgentCheckpointService}. */
    private String state;

    /** Resumed execution result summary (truncated to 4000 chars). */
    private String resultText;

    private String decisionNote;

    private String lastError;

    @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss")
    private LocalDateTime createdAt;

    @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss")
    private LocalDateTime updatedAt;

    @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss")
    private LocalDateTime expireAt;
}
