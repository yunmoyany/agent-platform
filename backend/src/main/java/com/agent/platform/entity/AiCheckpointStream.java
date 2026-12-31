package com.agent.platform.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.annotation.JsonFormat;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * Control-plane row for a long-running SSE stream checkpoint (断点续传).
 *
 * <p>State machine (all transitions are CAS edges in
 * {@code CheckpointStreamService}):
 * <pre>
 * STREAMING ──client gone, grace expired──▶ SUSPENDED ──resume CAS──▶ RESUMING ──▶ RESUMED
 *     │                                          │                                  └──▶ RESUME_FAILED
 *     ├──normal done / explicit stop──▶ RESUMED / STOPPED
 *     └──error──▶ RESUME_FAILED
 * </pre>
 */
@Data
@TableName("ai_checkpoint_stream")
public class AiCheckpointStream {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** Public resume key, e.g. {@code chk_} + 24-char hex. */
    private String checkpointKey;

    private Long userId;

    private Long sessionId;

    private Long agentId;

    private String traceId;

    /** One of the {@code STATE_*} constants in {@code CheckpointStreamService}. */
    private String state;

    /** Highest assigned event sequence number (0 when no event has been persisted yet). */
    private Integer lastSeq;

    /** Node instance id that currently holds the live upstream / resume lease. */
    private String leaseOwner;

    @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss")
    private LocalDateTime leaseUntil;

    private String resumeToken;

    private String resumeMode;

    private Long userMessageId;

    private Long assistantMessageId;

    private String pendingApprovalId;

    private String pendingCheckpointKey;

    private String pendingCallId;

    private String lastError;

    @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss")
    private LocalDateTime createdAt;

    @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss")
    private LocalDateTime updatedAt;

    @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss")
    private LocalDateTime expireAt;
}
