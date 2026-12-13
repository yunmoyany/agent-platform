# 系统架构与核心设计（Architecture & Design）

本文档说明 **Agent Platform** 的整体技术架构、核心链路时序、数据模型与安全防线设计，便于从后端工程视角快速理解系统实现。

---

## 1. 总体架构

```mermaid
flowchart TB
    subgraph Client["前端工作台（Vue 3.5 + Pinia + Element Plus）"]
        UI["对话 / Agent 配置 / 知识库 / RAG 评测 / 审计大盘 / 模型设置"]
        NGX["Nginx :8080<br/>SPA 静态托管 + SSE 无缓冲反代"]
        UI --> NGX
    end

    subgraph Backend["Spring Boot 3.5 + Spring AI 1.1 (:8083)"]
        FILTERS["过滤链：TraceIdFilter (MDC) → JwtAuthFilter → RateLimitFilter"]
        ORCH["ChatService（ReAct 编排 & Typed SSE）"]
        TOOL["ObservableToolCallback（统一装饰器）"]
        HITL["HitlApprovalService（CompletableFuture 挂起/唤醒）"]
        MODEL["DynamicChatModelFactory（多模型动态路由）"]
        RAG["KnowledgeBaseService（异步入库 + 两阶段检索）"]
        MCP_C["McpClientService（SSE / Streamable HTTP）"]
        MCP_S["BuiltinMcpController（内置 JSON-RPC 2.0 Server）"]

        FILTERS --> ORCH
        ORCH --> MODEL
        ORCH --> TOOL
        TOOL --> HITL
        TOOL --> RAG
        TOOL --> MCP_C
    end

    subgraph Infra["数据与基础设施"]
        MySQL[("MySQL 8.0 + Flyway<br/>14 张业务与审计表")]
        Redis[("Redis 7<br/>Hash 会话缓存 / 限流 / JWT 黑名单 / 向量缓存")]
        Qdrant[("Qdrant v1.13<br/>1024d HNSW Cosine + 多租户 Payload 索引")]
    end

    subgraph External["外部模型与服务"]
        LLM["任意 OpenAI 兼容 LLM<br/>DeepSeek / 通义千问 / GLM / OpenAI / Ollama"]
        DASH["阿里云百炼 DashScope<br/>text-embedding-v4 + gte-rerank-v2"]
        EXT_MCP["外部 MCP Servers"]
    end

    NGX -->|"REST + Typed SSE"| FILTERS
    MODEL --> LLM
    RAG --> DASH
    RAG --> Qdrant
    RAG --> MySQL
    ORCH --> MySQL
    ORCH --> Redis
    FILTERS --> Redis
    MCP_C --> EXT_MCP
    MCP_C --> MCP_S
```

---

## 2. ReAct 流式编排与 HITL 人工审批时序

核心设计思路：
- **统一装饰器拦截**：所有内置 `@Tool`、动态 RAG 工具与外部 MCP 工具均经 `ObservableToolCallback` 包装，实现 SSE 实时可观测、高危审批拦截与审计落库三合一。
- **非阻塞响应式输出**：`ChatService` 使用 Project Reactor `Sinks.Many` 创建单播 SSE 流，并将 Spring AI 流式调用调度到 `Schedulers.boundedElastic()`，确保阻塞式工具调用或 HITL 挂起不会阻塞 Web 事件循环线程。
- **竞态安全的挂起唤醒**：`HitlApprovalService` 在 `pending` Map 中保存 `CompletableFuture`，即使审批回调先于 `awaitDecision()` 到达，也不会丢失状态（由 `awaitDecision` 的 `finally` 块统一清理，避免内存泄漏）。

```mermaid
sequenceDiagram
    autonumber
    actor User as 用户 / Vue 前端
    participant Chat as ChatService (SSE)
    participant AI as Spring AI ChatClient
    participant CB as ObservableToolCallback
    participant HITL as HitlApprovalService
    participant Tool as 目标工具 (SQL / MCP)
    participant DB as MySQL (ai_approval_request / ai_tool_log)

    User->>Chat: POST /api/chat/stream (JWT + sessionId + message)
    Chat->>DB: 写入 user 消息并按 id < userMsgId 加载历史上下文
    Chat-->>User: SSE event: meta (sessionId, model, traceId)
    Chat->>AI: promptSpec.stream().chatResponse() [boundedElastic]
    AI->>CB: 触发工具调用 (如 executeReadOnlySql)
    CB-->>User: SSE event: tool_start

    alt 命中 Agent 高危审批策略
        CB->>HITL: createPending() 写入审批单并注册 CompletableFuture
        HITL->>DB: INSERT ai_approval_request (status=PENDING)
        CB-->>User: SSE event: approval_required (approvalId, params, timeout)
        CB->>HITL: awaitDecision(approvalId, 120s) [挂起当前工具线程]
        User->>HITL: POST /api/approvals/{id}/decide (approved=true/false)
        HITL->>DB: UPDATE status=APPROVED/REJECTED
        HITL-->>CB: future.complete(decision) [立即唤醒]
        CB-->>User: SSE event: approval_resolved
    end

    alt 审批通过（或无需审批）
        CB->>Tool: delegate.call(toolInput)
        Tool-->>CB: 工具返回结果
        CB->>DB: INSERT ai_tool_log (status=SUCCESS, costTimeMs, traceId)
        CB-->>User: SSE event: tool_end
    else 审批拒绝 / 超时
        CB->>DB: INSERT ai_tool_log (status=REJECTED/TIMEOUT)
        CB-->>User: SSE event: tool_end
        CB-->>AI: 返回拒绝提示（阻止重试）
    end

    AI-->>Chat: 流式生成最终回答 Token + Usage
    Chat-->>User: SSE event: token (流式增量推送)
    Chat->>DB: 写入 assistant 消息 + 按 traceId 回填 ai_tool_log.message_id
    Chat-->>User: SSE event: done (messageId, tokens, latencyMs)
```

---

## 3. 两阶段混合 RAG 管道

### 3.1 异步入库管道（Offline Ingestion）
1. **上传与校验**：`KnowledgeBaseService.uploadDocument()` 对文件名清洗防路径穿越（`savedPath.startsWith(dir)`），落盘并创建 `ai_document(status=PENDING)`，立即返回 HTTP 响应。
2. **线程池异步执行**：通过自代理调用 `@Async("ragIngestionExecutor")`（核心 2 线程、最大 6 线程、队列 100、`CallerRunsPolicy`、优雅停机等待 30s），状态流转 `PENDING -> PROCESSING -> COMPLETED / FAILED`。
3. **多格式解析与结构化切片**：
   - `DocumentParserService` 支持 `.txt / .md`（UTF-8）、`.pdf`（Apache PDFBox 3）、`.docx`（Apache POI 5）。
   - `TextChunker` 按 Markdown 标题与段落边界切分，结合滑窗重叠（默认 `chunkSize=450, overlap=80`）保持跨段语义连续性。
4. **微批向量化与双写索引**：
   - `QwenEmbeddingService.embedBatch()` 自动按 `<= 10` 条微批调用 `text-embedding-v4`（1024 维），严格满足 DashScope 单次批量上限。
   - 双写至 **Qdrant**（HNSW Cosine 索引，附带 `user_id / kb_id / doc_id` Payload 索引）与 **MySQL** `ai_chunk` 表（支持词法检索、切片预览与级联清理）。

### 3.2 在线两阶段检索（Online Retrieval）

```mermaid
flowchart LR
    Q["用户 Query"] --> EMB["QwenEmbeddingService<br/>Redis SHA-256 缓存 (24h)"]
    Q --> LEX["extractTerms()<br/>技术词优先 + 中英文停用词过滤"]
    EMB --> VEC["Qdrant HNSW 向量检索<br/>Payload Filter: user_id + kb_id"]
    LEX --> SQL["MySQL ai_chunk 词法匹配<br/>命中率打分"]
    VEC --> RRF["Stage-1: HybridSearchFusion<br/>加权 RRF (0.7/0.3, k=60) → Top-10"]
    SQL --> RRF
    RRF --> RERANK["Stage-2: QwenRerankService<br/>gte-rerank-v2 交叉编码器精排 → Top-K"]
    RERANK -.->|"API 异常自动降级"| RRF
```

详细的定量评测方法与实测数据见 [rag-evaluation.md](./rag-evaluation.md)。

---

## 4. 安全与多租户隔离设计

| 防线维度 | 实现组件 | 核心机制 |
| :--- | :--- | :--- |
| **身份认证与吊销** | `SecurityConfig`、`JwtUtil`、`JwtAuthFilter`、`AuthService` | 无状态 HS256 JWT，登出后将 `jti` 写入 Redis 黑名单（TTL 与 Token 剩余有效期一致） |
| **多租户数据隔离** | `KnowledgeBaseService`、`QdrantClientService`、`HistoryService` 等 | 全部业务查询按 `user_id` 强制归属校验；Qdrant 向量检索强制附加 `must: [{key: "user_id", value: userId}]` |
| **密钥静态加密** | `CryptoUtil` | 模型供应商 API Key 采用 **AES-256-GCM**（随机 12B IV + 128-bit 认证标签）加密落库，前端返回脱敏掩码 |
| **Text-to-SQL 护栏** | `SafeSqlValidator` | 仅允许单条 `SELECT`；阻断注释/多语句/DDL/DML/时间盲注；严格 8 张白名单分析表（屏蔽 `sys_user` 与 `ai_model_provider`）；强制 `LIMIT <= 50` |
| **防表达式注入** | `SafeMathEvaluator` | 手写递归下降算术解析器替代 `SpelExpressionParser`，限制字符白名单、最大长度 256 与递归深度 32，彻底消除 Prompt Injection 导致的 SpEL RCE |
| **接口限流** | `RateLimitFilter` | 基于 Redis 分钟级计数窗口限制 `/api/chat/*` 请求频率（按登录用户 ID 或客户端 IP 维度），Redis 异常时 Fail-Open 保障核心可用性 |
| **缓存与高并发优化** | `HistoryService` | 会话上下文缓存使用 Redis Hash（`agent:ctx:session:{sessionId}`），淘汰时执行 `O(1)` `DEL`，彻底避免生产禁用命令 `KEYS *` |

---

## 5. 数据库设计概览（Flyway V1–V3）

全部表结构由 Flyway 增量脚本管理（`backend/src/main/resources/db/migration/`），共 **14 张表**：

- **认证与模型扩展**：`sys_user`、`ai_model_provider`、`ai_mcp_server`
- **智能体与多轮对话**：`ai_agent`（含 `approval_tools_json`）、`ai_session`、`ai_message`（持久化 `tool_calls_json`、`citations_json`、Token 用量与耗时）
- **多租户知识库**：`ai_knowledge_base`、`ai_document`、`ai_chunk`（记录 Qdrant `point_id` 双向关联）
- **可观测与 HITL 审计**：`ai_tool_log`（含 `trace_id` 与异步回填的 `message_id`）、`ai_approval_request`
- **RAG 定量评测**：`ai_eval_dataset`、`ai_eval_case`（含 `reference_answer` 纯答案语料字段）、`ai_eval_run`
- **演示只读表**：`demo_city`（内置城市数据查询与 Text-to-SQL 分析示例）

---

## 6. 可观测性体系

- **全链路 TraceId**：`TraceIdFilter` 为每次请求注入 `traceId` 至 SLF4J MDC 与响应头 `X-Trace-Id`，贯穿日志、SSE `meta` 事件、`ai_tool_log` 与 `ai_approval_request`。
- **结构化审计与指标**：
  - `ToolLogService` 每次工具调用自动落库并递增 Micrometer 指标 `agent_tool_calls_total{tool, source, status}`。
  - `KnowledgeBaseService` 记录分模式检索耗时分布 `agent_rag_search_duration_seconds{mode}`。
  - 通过 Spring Boot Actuator 暴露 `/actuator/prometheus`，支持直接接入 Prometheus + Grafana。
- **交互式 API 文档**：集成 `springdoc-openapi` 暴露 `/swagger-ui/index.html`，内置 Bearer JWT 认证调试方案。
