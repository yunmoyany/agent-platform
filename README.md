# Agent Platform v2.0 · 全栈可观测 AI 智能体平台

基于 **Java 21 + Spring Boot 3.5 + Spring AI 1.1 + MySQL 8.0 + Redis 7 + Qdrant + 千问向量模型 (`text-embedding-v4`) + Vue 3.5** 构建的生产级 AI 智能体工作台，支持 **多模型路由、可配置 Agent、ReAct 工具调用、MCP 协议扩展、异步多格式混合 RAG、结构化 SSE 可观测审计与 JWT 多用户隔离**。

---

## 系统架构

```mermaid
flowchart TB
    FE["Vue 3.5 + Pinia + Element Plus<br/>Nginx :8080 (SSE 无缓冲代理)"] -->|"REST + Typed SSE (/api/*)"| BE["Spring Boot 3.5 + Spring AI 1.1 (:8083)<br/>JWT Auth / Redis 限流 / TraceId MDC / Agent 编排"]
    BE -->|"多模型动态路由 (OpenAI 兼容)"| LLM["智谱 GLM / DeepSeek / 通义千问 / OpenAI / Ollama"]
    BE -->|"OpenAI 兼容 Embeddings (1024d)"| EMB["阿里云百炼 · 千问 text-embedding-v4"]
    BE -->|"SSE / Streamable HTTP"| MCP["外部 MCP Tool Servers"]
    BE --> MySQL[("MySQL 8.0 (Flyway)<br/>用户 / Agent / 会话 / 审计日志 / 切片文本")]
    BE --> Redis[("Redis 7<br/>热会话缓存 / 限流 / JWT 吊销 / 查询向量缓存")]
    BE --> Qdrant[("Qdrant 向量库<br/>1024 维 HNSW 余弦索引 + 多租户 Payload 过滤")]
```

---

## 核心工程亮点

1. **全链路可观测 ReAct 编排 & 结构化 SSE 协议**
   - 自研 `ObservableToolCallback` 统一拦截内置工具、RAG 工具与 MCP 外部工具执行，实时推送 `meta / tool_start / tool_end / citation / token / done / error` 结构化 SSE 事件。
   - 每次工具调用自动落库 `ai_tool_log`（含入参、返回、状态、耗时、TraceId），前端提供可观测审计大盘与 KPI 统计，消息历史完整回放工具卡片与引用溯源。
2. **异步多格式 Hybrid RAG（千问 1024d + Qdrant HNSW + MySQL RRF 混合检索）**
   - 支持 `.txt / .md / .pdf / .docx` 文档上传，基于独立 `@Async` 线程池异步执行「解析 → 结构化滑窗切分 → 千问 `text-embedding-v4` 批量向量化（自动 <=10 条微批）→ Qdrant HNSW 入库」。
   - 检索侧采用 **Qdrant 余弦向量检索 + MySQL 关键词检索 + Reciprocal Rank Fusion (RRF) 融合**，支持相似度阈值过滤、Redis 查询向量缓存与前端切片预览。
3. **多模型动态路由 + Agent 工坊 + MCP 协议扩展**
   - 支持动态管理多个 OpenAI 兼容模型供应商（API Key 使用 **AES-256-GCM** 加密存储），可视化创建自定义智能体（System Prompt、模型、温度、历史窗口、工具开关、知识库绑定、MCP 绑定）。
   - 内置轻量级 **MCP Client**（支持 SSE 与 Streamable HTTP），可动态发现外部 MCP 工具并注入 Spring AI ReAct 工具循环。
4. **生产级安全与工程底座**
   - **安全加固**：以自研递归下降安全数学解析器 `SafeMathEvaluator` 替代 `SpelExpressionParser`，彻底消除 Prompt 注入引发的 SpEL RCE 风险；文件名路径穿越清洗与级联清理磁盘/Qdrant/MySQL。
   - **工程规范**：Spring Security + JWT 无状态认证与多用户数据隔离、Redis 滑动窗口限流、Flyway 数据库迁移、统一 `Result<T>` 响应体、`GlobalExceptionHandler`、MDC `X-Trace-Id` 链路日志与 JUnit 5 单测。

---

## 快速启动（Docker Compose 一键部署）

```bash
# 1. 复制环境变量模板并填入千问向量 Key（EMBEDDING_API_KEY）与对话模型 Key
cp .env.example .env

# 2. 一键构建并启动全部 5 个容器（MySQL 8 + Redis 7 + Qdrant + Backend + Frontend）
docker compose up -d --build

# 3. 查看运行状态
docker compose ps
```

浏览器访问 `http://<server-ip>:8080`，默认内置演示账号：**`admin` / `admin123`**。

> 如需在页面中直接体验对话，可点击左侧「模型与 MCP」填入智谱 GLM / DeepSeek / 通义千问 / OpenAI 任一 API Key 即可生效。

---

## 本地开发与测试

```bash
# 后端单元测试与打包
cd backend
mvn test
mvn clean package

# 前端开发与构建
cd frontend
npm install
npm run dev    # http://localhost:5175 (代理 /api -> 8083)
npm run build
```

---

## License

[MIT](./LICENSE)
