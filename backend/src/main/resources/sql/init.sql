-- ============================================
-- AI 智能体平台 数据库初始化脚本
-- 库:agent_platform   字符集:utf8mb4
-- ============================================
-- 建库(不存在才建):utf8mb4 兼容中文/emoji;该语句可重复执行
CREATE DATABASE IF NOT EXISTS agent_platform DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;
-- 切换到该库,后续建表/插数都在 agent_platform 下
USE agent_platform;

-- 1. 会话表(多会话管理 + 记忆的载体)
CREATE TABLE IF NOT EXISTS ai_session (
    id           BIGINT AUTO_INCREMENT PRIMARY KEY COMMENT '会话ID',
    title        VARCHAR(100)  NOT NULL DEFAULT '新对话' COMMENT '会话标题(首条消息自动生成)',
    model        VARCHAR(50)   NOT NULL DEFAULT 'glm-4-flash' COMMENT '使用的模型',
    message_count INT          NOT NULL DEFAULT 0 COMMENT '消息数',
    created_time DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updated_time DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间'
) ENGINE = InnoDB COMMENT 'AI 会话';

-- 2. 消息表(对话历史,多轮记忆的原料)
CREATE TABLE IF NOT EXISTS ai_message (
    id           BIGINT AUTO_INCREMENT PRIMARY KEY COMMENT '消息ID',
    session_id   BIGINT        NOT NULL COMMENT '所属会话ID',
    role         VARCHAR(20)   NOT NULL COMMENT '角色:user/assistant/tool',
    content      TEXT          NOT NULL COMMENT '消息内容(assistant 含 markdown)',
    created_time DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    -- 按会话查历史消息的二级索引(加载会话、组装上下文都按 session_id 过滤)
    KEY idx_session (session_id)
) ENGINE = InnoDB COMMENT 'AI 会话消息';

-- 3. 知识库文档表(RAG 的文档清单)
CREATE TABLE IF NOT EXISTS ai_document (
    id           BIGINT AUTO_INCREMENT PRIMARY KEY COMMENT '文档ID',
    filename     VARCHAR(255) NOT NULL COMMENT '原始文件名',
    chunk_count  INT          NOT NULL DEFAULT 0 COMMENT '切分后的片段数',
    status       TINYINT      NOT NULL DEFAULT 0 COMMENT '0=处理中 1=已完成 2=失败',
    created_time DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '上传时间'
) ENGINE = InnoDB COMMENT '知识库文档';

-- 4. 工具调用日志表(审计:智能体调了什么工具、参数、结果)
--    阶段 5 的预留表:目前仅建表,写入日志的业务代码尚未实现
CREATE TABLE IF NOT EXISTS ai_tool_log (
    id           BIGINT AUTO_INCREMENT PRIMARY KEY COMMENT '日志ID',
    session_id   BIGINT        NOT NULL COMMENT '会话ID',
    tool_name    VARCHAR(100)  NOT NULL COMMENT '工具名',
    tool_params  TEXT          COMMENT '工具入参(JSON)',
    tool_result  TEXT          COMMENT '工具结果(JSON)',
    cost_time_ms BIGINT        NOT NULL DEFAULT 0 COMMENT '工具执行耗时(ms)',
    created_time DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '调用时间'
) ENGINE = InnoDB COMMENT '工具调用日志';

-- 5. 知识库片段表(阶段 4:RAG 的 chunk 元数据,
--    向量本体存在 SimpleVectorStore 的本地文件中,这里记录
--    片段内容 + 向量库里的 chunk_id,用于删除和引用溯源)
CREATE TABLE IF NOT EXISTS ai_chunk (
    id           BIGINT AUTO_INCREMENT PRIMARY KEY COMMENT '片段ID',
    doc_id       BIGINT        NOT NULL COMMENT '所属文档ID',
    chunk_index  INT           NOT NULL COMMENT '片段在文档内的序号',
    chunk_id     VARCHAR(100)  NOT NULL COMMENT '向量库中的文档ID(doc-{docId}-{index})',
    content      TEXT          NOT NULL COMMENT '片段内容',
    created_time DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '入库时间',
    -- 按文档查询/删除片段时走的二级索引
    KEY idx_doc (doc_id)
) ENGINE = InnoDB COMMENT '知识库片段';

-- 6. 城市信息表(演示"查数据库"工具用)
CREATE TABLE IF NOT EXISTS demo_city (
    id         INT AUTO_INCREMENT PRIMARY KEY COMMENT '城市ID',
    name       VARCHAR(50)  NOT NULL COMMENT '城市名',
    province   VARCHAR(50)  NOT NULL COMMENT '省份',
    population INT          NOT NULL COMMENT '常住人口(万)',
    description VARCHAR(200) COMMENT '城市简介'
) ENGINE = InnoDB COMMENT '城市信息(工具调用演示)';

-- 城市示例数据(中国 10 个常见城市)
INSERT INTO demo_city (name, province, population, description) VALUES
('北京', '北京', 2184, '首都,政治文化中心'),
('上海', '上海', 2475, '经济金融中心'),
('广州', '广东', 1881, '华南经济中心,一线城市'),
('深圳', '广东', 1766, '科技之城,经济特区'),
('武汉', '湖北', 1374, '九省通衢,华中中心'),
('成都', '四川', 2094, '天府之国,西南枢纽'),
('杭州', '浙江', 1237, '数字经济之城,电商之都'),
('西安', '陕西', 1295, '十三朝古都,历史名城'),
('重庆', '重庆', 3213, '山城,直辖市'),
('长沙', '湖南', 1042, '星城,娱乐之都');
