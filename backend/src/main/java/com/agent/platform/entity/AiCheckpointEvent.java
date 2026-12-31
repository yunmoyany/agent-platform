package com.agent.platform.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.annotation.JsonFormat;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * Append-only SSE event log for a stream checkpoint. Rows are keyed by
 * {@code (checkpoint_key, seq)} so replay after a disconnect is ordered and idempotent.
 */
@Data
@TableName("ai_checkpoint_event")
public class AiCheckpointEvent {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String checkpointKey;

    private Long userId;

    private Long sessionId;

    /** Monotonic per checkpoint, starting at 1. */
    private Integer seq;

    /** SSE event name ({@code meta}, {@code token}, {@code tool_start}, ...). */
    private String event;

    /** JSON-serialized SSE event data (already masked / sanitized before persistence). */
    private String payloadJson;

    @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss")
    private LocalDateTime createdAt;
}
