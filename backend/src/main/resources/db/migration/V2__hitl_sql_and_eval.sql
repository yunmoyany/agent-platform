-- =====================================================================
-- Agent Platform v2.1 Migration: HITL Approval + RAG Eval Benchmark
-- =====================================================================

-- 1. Add HITL approval policy column to ai_agent
ALTER TABLE ai_agent
    ADD COLUMN approval_tools_json TEXT COMMENT 'JSON list of tool names requiring human-in-the-loop approval' AFTER enabled_tools_json;

UPDATE ai_agent
SET approval_tools_json = '["executeReadOnlySql"]'
WHERE approval_tools_json IS NULL;

-- 2. Human-in-the-Loop Tool Approval Requests
CREATE TABLE IF NOT EXISTS ai_approval_request (
    id            VARCHAR(64)  PRIMARY KEY,
    user_id       BIGINT       NOT NULL,
    session_id    BIGINT       DEFAULT NULL,
    trace_id      VARCHAR(64)  DEFAULT NULL,
    tool_name     VARCHAR(120) NOT NULL,
    tool_source   VARCHAR(32)  NOT NULL DEFAULT 'BUILTIN',
    tool_params   TEXT         DEFAULT NULL,
    status        VARCHAR(20)  NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING/APPROVED/REJECTED/TIMEOUT',
    decision_note VARCHAR(300) DEFAULT NULL,
    created_time  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    decided_time  DATETIME     DEFAULT NULL,
    KEY idx_apr_user_time (user_id, created_time)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT 'HITL High-Risk Tool Approval Audit';

-- 3. RAG Evaluation Datasets
CREATE TABLE IF NOT EXISTS ai_eval_dataset (
    id           BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id      BIGINT       NOT NULL,
    kb_id        BIGINT       NOT NULL,
    name         VARCHAR(120) NOT NULL,
    description  VARCHAR(300) DEFAULT '',
    case_count   INT          NOT NULL DEFAULT 0,
    created_time DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    KEY idx_eval_ds_user (user_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT 'RAG Evaluation Datasets';

-- 4. RAG Evaluation Test Cases
CREATE TABLE IF NOT EXISTS ai_eval_case (
    id                BIGINT AUTO_INCREMENT PRIMARY KEY,
    dataset_id        BIGINT       NOT NULL,
    query             VARCHAR(500) NOT NULL,
    expected_keyword  VARCHAR(255) NOT NULL COMMENT 'Expected ground-truth keyword/concept in retrieved chunk',
    expected_doc_name VARCHAR(255) DEFAULT NULL,
    created_time      DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    KEY idx_eval_case_ds (dataset_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT 'RAG Evaluation Cases';

-- 5. RAG Evaluation Runs (Vector vs Keyword vs Hybrid RRF quantitative comparison)
CREATE TABLE IF NOT EXISTS ai_eval_run (
    id              BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id         BIGINT       NOT NULL,
    dataset_id      BIGINT       NOT NULL,
    kb_id           BIGINT       NOT NULL,
    top_k           INT          NOT NULL DEFAULT 5,
    threshold       DOUBLE       NOT NULL DEFAULT 0.25,
    total_cases     INT          NOT NULL DEFAULT 0,
    vector_recall   DOUBLE       NOT NULL DEFAULT 0,
    keyword_recall  DOUBLE       NOT NULL DEFAULT 0,
    hybrid_recall   DOUBLE       NOT NULL DEFAULT 0,
    vector_mrr      DOUBLE       NOT NULL DEFAULT 0,
    keyword_mrr     DOUBLE       NOT NULL DEFAULT 0,
    hybrid_mrr      DOUBLE       NOT NULL DEFAULT 0,
    vector_avg_ms   BIGINT       NOT NULL DEFAULT 0,
    keyword_avg_ms  BIGINT       NOT NULL DEFAULT 0,
    hybrid_avg_ms   BIGINT       NOT NULL DEFAULT 0,
    details_json    LONGTEXT     DEFAULT NULL,
    created_time    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    KEY idx_eval_run_user (user_id, created_time),
    KEY idx_eval_run_ds (dataset_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT 'RAG Quantitative Evaluation Runs';
