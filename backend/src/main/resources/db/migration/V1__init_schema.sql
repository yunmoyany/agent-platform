-- =====================================================================
-- Agent Platform v2.0 Schema Migration (MySQL 8.0 InnoDB / utf8mb4)
-- =====================================================================

-- 1. Users
CREATE TABLE IF NOT EXISTS sys_user (
    id            BIGINT AUTO_INCREMENT PRIMARY KEY,
    username      VARCHAR(64)  NOT NULL UNIQUE,
    password_hash VARCHAR(120) NOT NULL,
    nickname      VARCHAR(64)  NOT NULL,
    role          VARCHAR(32)  NOT NULL DEFAULT 'USER',
    created_time  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_time  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT 'Platform Users';

-- 2. Model Providers (Multi-Model OpenAI-compatible routing)
CREATE TABLE IF NOT EXISTS ai_model_provider (
    id               BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id          BIGINT       NOT NULL,
    name             VARCHAR(100) NOT NULL,
    provider_type    VARCHAR(32)  NOT NULL DEFAULT 'OPENAI_COMPATIBLE',
    base_url         VARCHAR(255) NOT NULL,
    completions_path VARCHAR(128) NOT NULL DEFAULT '/v1/chat/completions',
    api_key_enc      TEXT         NOT NULL,
    default_model    VARCHAR(100) NOT NULL,
    models_json      TEXT         COMMENT 'JSON array of available model names',
    is_system        TINYINT      NOT NULL DEFAULT 0,
    enabled          TINYINT      NOT NULL DEFAULT 1,
    created_time     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_time     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    KEY idx_provider_user (user_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT 'LLM Model Providers';

-- 3. MCP Servers (SSE external tool servers)
CREATE TABLE IF NOT EXISTS ai_mcp_server (
    id               BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id          BIGINT       NOT NULL,
    name             VARCHAR(100) NOT NULL,
    description      VARCHAR(255) DEFAULT '',
    transport_type   VARCHAR(32)  NOT NULL DEFAULT 'SSE',
    endpoint_url     VARCHAR(500) NOT NULL,
    headers_json     TEXT         COMMENT 'Encrypted or JSON custom headers',
    enabled          TINYINT      NOT NULL DEFAULT 1,
    last_sync_status VARCHAR(32)  DEFAULT 'UNCHECKED',
    last_sync_error  VARCHAR(500) DEFAULT NULL,
    tools_cache_json LONGTEXT     COMMENT 'Cached discovered MCP tools metadata',
    created_time     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_time     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    KEY idx_mcp_user (user_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT 'MCP Tool Servers';

-- 4. Knowledge Bases
CREATE TABLE IF NOT EXISTS ai_knowledge_base (
    id            BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id       BIGINT       NOT NULL,
    name          VARCHAR(100) NOT NULL,
    description   VARCHAR(300) DEFAULT '',
    chunk_size    INT          NOT NULL DEFAULT 450,
    chunk_overlap INT          NOT NULL DEFAULT 80,
    doc_count     INT          NOT NULL DEFAULT 0,
    created_time  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_time  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    KEY idx_kb_user (user_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT 'Knowledge Bases';

-- 5. Knowledge Documents (Async ingestion pipeline)
CREATE TABLE IF NOT EXISTS ai_document (
    id            BIGINT AUTO_INCREMENT PRIMARY KEY,
    kb_id         BIGINT       NOT NULL,
    user_id       BIGINT       NOT NULL,
    filename      VARCHAR(255) NOT NULL,
    storage_path  VARCHAR(500) NOT NULL,
    file_type     VARCHAR(20)  NOT NULL,
    file_size     BIGINT       NOT NULL DEFAULT 0,
    chunk_count   INT          NOT NULL DEFAULT 0,
    status        VARCHAR(20)  NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING/PROCESSING/COMPLETED/FAILED',
    error_message VARCHAR(500) DEFAULT NULL,
    created_time  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_time  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    KEY idx_doc_kb (kb_id),
    KEY idx_doc_user (user_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT 'Knowledge Documents';

-- 6. Knowledge Chunks (Text + Qdrant point reference for Hybrid Search & Preview)
CREATE TABLE IF NOT EXISTS ai_chunk (
    id           BIGINT AUTO_INCREMENT PRIMARY KEY,
    doc_id       BIGINT       NOT NULL,
    kb_id        BIGINT       NOT NULL,
    user_id      BIGINT       NOT NULL,
    chunk_index  INT          NOT NULL,
    point_id     VARCHAR(64)  NOT NULL COMMENT 'Qdrant UUID point id',
    content      TEXT         NOT NULL,
    char_count   INT          NOT NULL DEFAULT 0,
    created_time DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    KEY idx_chunk_doc (doc_id),
    KEY idx_chunk_kb_user (kb_id, user_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT 'Knowledge Document Chunks';

-- 7. Configurable Agents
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
    enabled_tools_json  TEXT         COMMENT 'JSON list of built-in tool names',
    mcp_server_ids_json TEXT         COMMENT 'JSON list of bound MCP server IDs',
    kb_ids_json         TEXT         COMMENT 'JSON list of bound knowledge base IDs',
    rag_top_k           INT          NOT NULL DEFAULT 5,
    rag_threshold       DOUBLE       NOT NULL DEFAULT 0.35,
    is_builtin          TINYINT      NOT NULL DEFAULT 0,
    created_time        DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_time        DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    KEY idx_agent_user (user_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT 'Configurable AI Agents';

-- 8. Sessions
CREATE TABLE IF NOT EXISTS ai_session (
    id            BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id       BIGINT       NOT NULL,
    agent_id      BIGINT       DEFAULT NULL,
    title         VARCHAR(120) NOT NULL DEFAULT '新对话',
    model_name    VARCHAR(100) NOT NULL DEFAULT 'glm-4-flash',
    message_count INT          NOT NULL DEFAULT 0,
    created_time  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_time  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    KEY idx_session_user_updated (user_id, updated_time)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT 'Chat Sessions';

-- 9. Messages (including persisted tool call & citation snapshots)
CREATE TABLE IF NOT EXISTS ai_message (
    id                BIGINT AUTO_INCREMENT PRIMARY KEY,
    session_id        BIGINT       NOT NULL,
    user_id           BIGINT       NOT NULL,
    role              VARCHAR(20)  NOT NULL COMMENT 'user/assistant',
    content           LONGTEXT     NOT NULL,
    tool_calls_json   LONGTEXT     DEFAULT NULL,
    citations_json    LONGTEXT     DEFAULT NULL,
    prompt_tokens     INT          DEFAULT 0,
    completion_tokens INT          DEFAULT 0,
    latency_ms        BIGINT       DEFAULT 0,
    created_time      DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    KEY idx_msg_session (session_id, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT 'Chat Messages';

-- 10. Tool Execution Audit Logs
CREATE TABLE IF NOT EXISTS ai_tool_log (
    id            BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id       BIGINT       NOT NULL,
    session_id    BIGINT       DEFAULT NULL,
    message_id    BIGINT       DEFAULT NULL,
    trace_id      VARCHAR(64)  DEFAULT NULL,
    tool_name     VARCHAR(120) NOT NULL,
    tool_source   VARCHAR(32)  NOT NULL DEFAULT 'BUILTIN' COMMENT 'BUILTIN/RAG/MCP',
    tool_params   TEXT         DEFAULT NULL,
    tool_result   LONGTEXT     DEFAULT NULL,
    status        VARCHAR(20)  NOT NULL DEFAULT 'SUCCESS' COMMENT 'SUCCESS/ERROR',
    error_message VARCHAR(500) DEFAULT NULL,
    cost_time_ms  BIGINT       NOT NULL DEFAULT 0,
    created_time  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    KEY idx_tool_log_user_time (user_id, created_time),
    KEY idx_tool_log_name (tool_name),
    KEY idx_tool_log_session (session_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT 'Agent Tool Execution Audit Logs';

-- 11. Built-in Demo City Table (for queryCityInfo tool)
CREATE TABLE IF NOT EXISTS demo_city (
    id          INT AUTO_INCREMENT PRIMARY KEY,
    name        VARCHAR(50)  NOT NULL UNIQUE,
    province    VARCHAR(50)  NOT NULL,
    population  INT          NOT NULL,
    description VARCHAR(200) DEFAULT NULL
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT 'Demo City Data for Built-in DB Tool';

INSERT IGNORE INTO demo_city (name, province, population, description) VALUES
('北京', '北京', 2184, '首都，政治文化与科技创新中心'),
('上海', '上海', 2475, '国际经济金融贸易与航运中心'),
('广州', '广东', 1881, '华南经济与商贸中心，国家中心城市'),
('深圳', '广东', 1766, '粤港澳大湾区科技与硬件创新之城'),
('武汉', '湖北', 1374, '九省通衢，华中科教与交通枢纽'),
('成都', '四川', 2094, '天府之国，西南地区经济与科技中心'),
('杭州', '浙江', 1237, '数字经济与电商之都'),
('西安', '陕西', 1295, '十三朝古都，西北地区科研与历史名城'),
('重庆', '重庆', 3213, '山城直辖市，长江上游经济中心'),
('长沙', '湖南', 1042, '星城，工程机械与文创之都');
