-- =====================================================================
-- Agent Platform v2.9 Migration: Agent Checkpoint State Machine
-- Persists long-running HITL tool approvals so a suspended SSE thread /
-- restarted process can resume an approved read-only tool later.
-- =====================================================================

CREATE TABLE IF NOT EXISTS ai_agent_checkpoint (
    id             BIGINT AUTO_INCREMENT PRIMARY KEY,
    checkpoint_key VARCHAR(64)  NOT NULL COMMENT 'Public resume key (chk_ + UUID short)',
    user_id        BIGINT       NOT NULL,
    session_id     BIGINT       DEFAULT NULL,
    approval_id    VARCHAR(64)  DEFAULT NULL COMMENT 'Associated HITL approval request id (one checkpoint per approval)',
    tool_name      VARCHAR(128) NOT NULL,
    params_json    TEXT         DEFAULT NULL COMMENT 'Tool input parameter snapshot (tool args only; never API keys)',
    state          VARCHAR(32)  NOT NULL DEFAULT 'WAITING_APPROVAL' COMMENT 'WAITING_APPROVAL/APPROVED_PENDING_RESUME/REJECTED/EXPIRED/RESUMING/RESUMED/RESUME_FAILED',
    result_text    TEXT         DEFAULT NULL COMMENT 'Resumed execution result summary (truncated)',
    decision_note  VARCHAR(500) DEFAULT NULL,
    last_error     VARCHAR(500) DEFAULT NULL,
    created_at     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    expire_at      DATETIME     NOT NULL,
    UNIQUE KEY uk_chk_approval (approval_id),
    KEY idx_chk_user_state (user_id, state, id),
    KEY idx_chk_expire (expire_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT 'Agent Checkpoint: persisted HITL resume state machine';
