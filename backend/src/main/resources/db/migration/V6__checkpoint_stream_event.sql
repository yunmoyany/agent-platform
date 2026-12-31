-- =====================================================================
-- Agent Platform v2.9 Migration: Checkpoint Streaming Resume
-- Adds the long-running SSE stream control plane (ai_checkpoint_stream)
-- and the append-only SSE event log (ai_checkpoint_event) used to replay
-- generated output after a client disconnect (S1) and, later, across
-- process restarts.
-- =====================================================================

CREATE TABLE IF NOT EXISTS ai_checkpoint_stream (
    id                     BIGINT AUTO_INCREMENT PRIMARY KEY,
    checkpoint_key         VARCHAR(64)  NOT NULL COMMENT 'chk_ + 24-hex, same prefix convention as ai_agent_checkpoint',
    user_id                BIGINT       NOT NULL,
    session_id             BIGINT       DEFAULT NULL,
    agent_id               BIGINT       DEFAULT NULL,
    trace_id               VARCHAR(64)  DEFAULT NULL,
    state                  VARCHAR(32)  NOT NULL DEFAULT 'STREAMING' COMMENT 'STREAMING/SUSPENDED/RESUMING/RESUMED/RESUME_FAILED/AUTO_EXPIRED/STOPPED',
    last_seq               INT          NOT NULL DEFAULT 0,
    lease_owner            VARCHAR(128) DEFAULT NULL COMMENT 'node instance id holding the live upstream / resume lease',
    lease_until            DATETIME     DEFAULT NULL,
    resume_token           VARCHAR(64)  DEFAULT NULL,
    resume_mode            VARCHAR(32)  DEFAULT NULL COMMENT 'LIVE_RECONNECT/PREFIX_CONTINUE/TOOL_REPLAY',
    user_message_id        BIGINT       DEFAULT NULL,
    assistant_message_id   BIGINT       DEFAULT NULL,
    pending_approval_id    VARCHAR(64)  DEFAULT NULL COMMENT 'Related ai_approval_request.id',
    pending_checkpoint_key VARCHAR(64)  DEFAULT NULL COMMENT 'Related ai_agent_checkpoint.checkpoint_key',
    pending_call_id        VARCHAR(32)  DEFAULT NULL,
    last_error             VARCHAR(500) DEFAULT NULL,
    created_at             DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at             DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    expire_at              DATETIME     NOT NULL,
    UNIQUE KEY uk_cs_key (checkpoint_key),
    KEY idx_cs_user_state (user_id, state, id),
    KEY idx_cs_user_session (user_id, session_id, id),
    KEY idx_cs_lease (lease_until),
    KEY idx_cs_expire (expire_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT 'Long-stream checkpoint control plane and lease';

CREATE TABLE IF NOT EXISTS ai_checkpoint_event (
    id             BIGINT AUTO_INCREMENT PRIMARY KEY,
    checkpoint_key VARCHAR(64)  NOT NULL,
    user_id        BIGINT       NOT NULL,
    session_id     BIGINT       DEFAULT NULL,
    seq            INT          NOT NULL COMMENT 'Monotonic per checkpoint, starting at 1',
    event          VARCHAR(32)  NOT NULL COMMENT 'SSE event name',
    payload_json   MEDIUMTEXT   NOT NULL COMMENT 'JSON serialized SSE event data (masked)',
    created_at     DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_cpe_key_seq (checkpoint_key, seq),
    KEY idx_cpe_user_key (user_id, checkpoint_key, seq),
    KEY idx_cpe_created (created_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT 'Append-only SSE event log (checkpoint replay source)';
