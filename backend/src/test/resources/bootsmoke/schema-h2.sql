-- =====================================================================
-- Minimal H2 (MODE=MySQL) schema used ONLY by StartupWiringSmokeTest.
--
-- The production Flyway migrations (db/migration/V1..V5) are MySQL 8 specific
-- (ENGINE=InnoDB, inline KEY, ON UPDATE CURRENT_TIMESTAMP, stored routines) and
-- are intentionally disabled in the smoke context. This script recreates just
-- the tables touched during a real application bootstrap so the real
-- BootstrapDataInitializer / KbDocumentRecoveryRunner ApplicationRunners and
-- the MyBatis-Plus mappers can execute against the primary datasource.
-- =====================================================================

CREATE TABLE IF NOT EXISTS sys_user (
    id            BIGINT AUTO_INCREMENT PRIMARY KEY,
    username      VARCHAR(64)  NOT NULL UNIQUE,
    password_hash VARCHAR(120) NOT NULL,
    nickname      VARCHAR(64)  NOT NULL,
    role          VARCHAR(32)  NOT NULL DEFAULT 'USER',
    created_time  TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_time  TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS ai_model_provider (
    id               BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id          BIGINT       NOT NULL,
    name             VARCHAR(100) NOT NULL,
    provider_type    VARCHAR(32)  NOT NULL DEFAULT 'OPENAI_COMPATIBLE',
    base_url         VARCHAR(255) NOT NULL,
    completions_path VARCHAR(128) NOT NULL DEFAULT '/v1/chat/completions',
    api_key_enc      TEXT         NOT NULL,
    default_model    VARCHAR(100) NOT NULL,
    models_json      TEXT,
    is_system        TINYINT      NOT NULL DEFAULT 0,
    enabled          TINYINT      NOT NULL DEFAULT 1,
    created_time     TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_time     TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS ai_mcp_server (
    id               BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id          BIGINT       NOT NULL,
    name             VARCHAR(100) NOT NULL,
    description      VARCHAR(255) DEFAULT '',
    transport_type   VARCHAR(32)  NOT NULL DEFAULT 'SSE',
    endpoint_url     VARCHAR(500) NOT NULL,
    headers_json     TEXT,
    enabled          TINYINT      NOT NULL DEFAULT 1,
    last_sync_status VARCHAR(32)  DEFAULT 'UNCHECKED',
    last_sync_error  VARCHAR(500) DEFAULT NULL,
    tools_cache_json TEXT,
    created_time     TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_time     TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS ai_knowledge_base (
    id            BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id       BIGINT       NOT NULL,
    name          VARCHAR(100) NOT NULL,
    description   VARCHAR(300) DEFAULT '',
    chunk_size    INT          NOT NULL DEFAULT 450,
    chunk_overlap INT          NOT NULL DEFAULT 80,
    doc_count     INT          NOT NULL DEFAULT 0,
    created_time  TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_time  TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS ai_agent (
    id                  BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id             BIGINT       NOT NULL,
    name                VARCHAR(100) NOT NULL,
    avatar              VARCHAR(32)  NOT NULL DEFAULT 'Bot',
    description         VARCHAR(300) DEFAULT '',
    system_prompt       TEXT         NOT NULL,
    provider_id         BIGINT       DEFAULT NULL,
    model_name          VARCHAR(100) DEFAULT 'glm-4-flash',
    temperature         DOUBLE       NOT NULL DEFAULT 0.7,
    max_history         INT          NOT NULL DEFAULT 20,
    enabled_tools_json  TEXT,
    approval_tools_json TEXT,
    mcp_server_ids_json TEXT,
    kb_ids_json         TEXT,
    rag_top_k           INT          NOT NULL DEFAULT 5,
    rag_threshold       DOUBLE       NOT NULL DEFAULT 0.35,
    is_builtin          TINYINT      NOT NULL DEFAULT 0,
    created_time        TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_time        TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS ai_document (
    id            BIGINT AUTO_INCREMENT PRIMARY KEY,
    kb_id         BIGINT       NOT NULL,
    user_id       BIGINT       NOT NULL,
    filename      VARCHAR(255) NOT NULL,
    storage_path  VARCHAR(500) NOT NULL,
    file_type     VARCHAR(20)  NOT NULL,
    file_size     BIGINT       NOT NULL DEFAULT 0,
    chunk_count   INT          NOT NULL DEFAULT 0,
    status        VARCHAR(20)  NOT NULL DEFAULT 'PENDING',
    error_message VARCHAR(500) DEFAULT NULL,
    created_time  TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_time  TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP
);
