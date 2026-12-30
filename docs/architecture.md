# 系统架构与核心设计（Architecture & Design）

本文档说明 **Agent Platform** 的整体技术架构、分布式 HITL 时序、并发两阶段 RAG 管道、纵深安全护栏与数据模型设计，便于从 Java 后端工程视角快速理解系统实现。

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
        FILTERS["过滤链：TraceIdFilter (MDC) → JwtAuthFilter → RateLimitFilter (Lua ZSET)"]
        ORCH["ChatService（ReAct 编排 + Typed SSE + doOnCancel 断连取消）"]
        TOOL["ObservableToolCallback + ToolContextHolder（租户绑定与清理）"]
        HITL["HitlApprovalService（DB CAS + Pub/Sub 唤醒 + DB 对账兜底 + 断连取消）"]
        GUARD["安全护栏：SafeSqlValidator (JSqlParser AST) / SafeMathEvaluator / SafeUrlValidator (SSRF)"]
        MODEL["DynamicChatModelFactory（多模型动态路由）"]
        RAG["KnowledgeBaseService（双线程池异步入库 + 并发两阶段检索）"]
        MCP_C["McpClientService（SSE / Streamable HTTP）"]
        MCP_S["BuiltinMcpController（回环锁死内置 JSON-RPC 2.0 Server）"]

        FILTERS --> ORCH
        ORCH --> MODEL
        ORCH --> TOOL
        TOOL --> HITL
        TOOL --> GUARD
        TOOL --> RAG
        TOOL --> MCP_C
    end

    subgraph Infra["数据与基础设施"]
        MySQL[("MySQL 8.0 + Flyway V1–V5<br/>15 张业务 / 审计 / 评测 / Checkpoint 表")]
        Redis[("Redis 7<br/>Lua 滑动窗口 / PubSub / Hash 缓存 / JWT 黑名单 / 向量缓存")]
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
    HITL --> Redis
    FILTERS --> Redis
    MCP_C --> EXT_MCP
    MCP_C --> MCP_S
```

---

## 2. ReAct 流式编排与分布式 HITL 审批时序

核心并发与可靠性设计：
- **非阻塞响应式桥接与断连取消**：`ChatService` 使用 Project Reactor `Sinks.Many` 汇聚模型流与工具事件，并将执行调度到 `Schedulers.boundedElastic()`；通过 `sink.asFlux().doOnCancel(upstream::dispose)` + `AtomicBoolean finalized` 守卫，保证客户端点击「停止」或关闭页面时立刻中断上游 LLM 请求与挂起等待，杜绝 Token 浪费与线程泄漏。
- **消除唤醒丢失竞态（Happens-Before）**：`HitlApprovalService.createPending()` **先将 `CompletableFuture` 注册进 `pending` Map，再执行 `approvalMapper.insert()`**（写库异常时回滚移除），确保审批单对任意线程/节点可见的瞬间 Future 必已就绪；统一由 `awaitDecision()` 的 `finally` 清理，杜绝竞态与内存泄漏。
- **分段等待 + DB 状态对账兜底**：`awaitDecision()` 不再单次长阻塞 `future.get(timeout)`，而是按 **2 秒分段 `future.get(min(2000ms, remaining))`** 轮询；每次醒来后读取 DB 最新状态对账——Redis Pub/Sub 为主实时唤醒通道，一旦 Pub/Sub 消息丢失或跨节点唤醒丢失，以库内 `ai_approval_request` 决议状态为准（`APPROVED` / `REJECTED` 等终态直接还原为决策），超时边界上 DB 已决议状态胜出，避免消息丢失导致挂死。
- **断连/流错误主动取消挂起审批**：SSE 客户端断连（`doOnCancel`）与模型流报错（`err` 回调）都会遍历当前回合 `ToolExecutionContext` 记录的待决议审批 ID，调用 `cancelPending()`：本地 Future 以「审批流提前中止」决策完成唤醒，DB 行标记为 `TIMEOUT`，被阻塞的工具线程不再干等 120s 超时；`ai_approval_request` 状态 CAS 语义（`WHERE id=? AND user_id=? AND status='PENDING'`）保持不变。
- **多副本集群扩展（DB CAS + Redis Pub/Sub）**：审批决策通过 `WHERE id=? AND user_id=? AND status='PENDING'` 原子条件更新防止并发重复审批；成功后既执行本地快速唤醒，又通过 `RedisPubSubConfig` 向 `agent:hitl:resolved` 频道广播，负载均衡落到其他节点也能跨实例唤醒持有 `CompletableFuture` 的节点。

```mermaid
sequenceDiagram
    autonumber
    actor User as 用户 / Vue 前端
    participant NodeA as Backend Node A (SSE + ReAct)
    participant NodeB as Backend Node B (/decision)
    participant Redis as Redis Pub/Sub (agent:hitl:resolved)
    participant DB as MySQL (ai_approval_request)

    User->>NodeA: POST /api/chat/stream
    NodeA-->>User: SSE event: meta / tool_start
    Note over NodeA: 先 pending.put(id, future) 再 INSERT DB（防唤醒丢失）
    NodeA->>DB: INSERT ai_approval_request (status=PENDING)
    NodeA-->>User: SSE event: approval_required (approvalId, params)
    Note over NodeA: 工具线程分段 future.get(2s) 挂起；每段醒来对账 DB 最新状态（Pub/Sub 丢包兜底）

    User->>NodeB: POST /api/approvals/{id}/decision (负载均衡命中任意节点)
    NodeB->>DB: UPDATE ... WHERE id=? AND user_id=? AND status='PENDING' (CAS)
    DB-->>NodeB: affectedRows = 1（若为 0 则抛出 409 CONFLICT）
    NodeB->>Redis: PUBLISH agent:hitl:resolved {approvalId, approved, status, note}
    Redis-->>NodeA: onPubSubMessage() -> future.complete(decision)
    Note over NodeA: Pub/Sub 唤醒；若消息丢失，DB 对账轮询读到终态后同样还原决策
    Note over NodeA: Node A 毫秒级唤醒，绑定 ToolContextHolder 执行受控工具
    NodeA-->>User: SSE event: approval_resolved -> tool_end -> token -> done

    Note over NodeA,User: 断连 / 模型流报错：cancelPending() 完成 Future 唤醒 + DB 标记 TIMEOUT，释放被阻塞工具线程
```

---

## 3. 双线程池异步入库与并发两阶段 RAG 管道

### 3.1 异步入库管道（`ragIngestionExecutor`）
1. **路径防穿越与落盘**：`KnowledgeBaseService.uploadDocument()` 清洗文件名并校验 `savedPath.startsWith(dir)`，创建 `ai_document(status=PENDING)` 后立即返回。
2. **异步解析与切分**：通过自代理调用 `@Async("ragIngestionExecutor")`（核心 2 / 最大 6 / 队列 100 / `CallerRunsPolicy` / 30s 优雅停机），支持 `.txt / .md / .pdf (PDFBox 3) / .docx (POI 5)`，经 `TextChunker` 按标题与段落滑窗切分（默认 `450 / 80`）。
3. **微批向量化与双写**：`QwenEmbeddingService.embedBatch()` 自动 `<= 10` 微批调用 `text-embedding-v4`（1024 维），双写 **Qdrant**（HNSW Cosine + `user_id / kb_id / doc_id` Payload 索引）与 **MySQL** `ai_chunk`。

### 3.2 并发两阶段在线检索（`ragRetrievalExecutor`）

```mermaid
flowchart LR
    Q["用户 Query"] --> CACHE["SemanticSearchCache 命中短路<br/>userId/kbIds/topK/threshold/mode 分桶隔离<br/>精确文本 + 余弦相似度 (≥0.96)"]
    CACHE -->|"miss / bypass"| P1["CompletableFuture 1<br/>QwenEmbeddingService (Redis 24h SHA-256)<br/>→ Qdrant HNSW (Payload: user_id + kb_id)"]
    CACHE -->|"miss / bypass"| P2["CompletableFuture 2<br/>extractTerms (ASCII 技术词 + 停用词过滤)<br/>→ MySQL ai_chunk 词法匹配"]
    P1 --> RRF["Stage-1: HybridSearchFusion<br/>并发双路汇合 · 加权 RRF (0.7/0.3, k=60) → Top-10"]
    P2 --> RRF
    RRF --> RERANK["Stage-2: QwenRerankService<br/>gte-rerank-v2 交叉编码器精排 → Top-K"]
    RERANK -.->|"API 异常自动降级"| RRF
    RERANK --> PUT["检索完成后 put 回写缓存<br/>Embedding 异常降级 miss 不阻断主流程"]
```

`KnowledgeBaseService.search(...)` 入口先经 `SemanticSearchCache.lookup(...)` 短路：命中即返回缓存快照，未命中才并发跑双路召回；结果汇总后 `put(...)` 回写。知识库删除、文档上传 / 删除 / 重试、异步入库收尾（含失败）与卡死恢复等语料变更点均调用 `invalidateKb(userId, kbId)` 精确失效 ALL 桶与相关列表桶。缓存分桶键首维为 `userId` 做租户硬隔离，Caffeine 有界容量 + TTL 600s 过期；Embedding 不可用或内部异常一律降级 miss 放行。详细设计见 [semantic-cache.md](./semantic-cache.md)。

详细的定量评测方法与实测数据见 [rag-evaluation.md](./rag-evaluation.md)。

---

## 4. 纵深安全与多租户隔离设计

| 防线维度 | 实现组件 | 核心机制 |
| :--- | :--- | :--- |
| **Text-to-SQL 三重防线** | `SafeSqlValidator`、`ToolContextHolder`、`AgentTools`、`SqlToolDataSourceConfig` | ① **应用层 AST**：JSqlParser 5.2 深度遍历整棵 AST（含子查询/`UNION`/`WITH` CTE），阻断非 `SELECT`、加锁读、跨库 Schema、高危函数与 `OFFSET > 1000`，对 7 张多租户分析表自动注入括号包裹的 `(orig_where) AND <alias>.user_id = ?` 防 `OR 1=1` 逃逸；② **数据库层最小授权**：专属只读账号 `agent_readonly` 仅对 8 张白名单表 `SELECT`，隔离 `sys_user`（密码哈希）与 `ai_model_provider`（加密密钥列），无写/DDL/DCL 权限；③ **只读事务与超时**：专用 Hikari 只读池 + `readOnly=true` 事务模板，语句超时 `app.sql-tool.query-timeout-seconds`（默认 5s）。详见 [readonly-sql.md](./readonly-sql.md) |
| **防 SpEL 表达式 RCE** | `SafeMathEvaluator` | 手写递归下降算术解析器替代 `SpelExpressionParser`，限制字符白名单、最大长度 256 与递归深度 32，彻底消除 Prompt Injection 导致的 RCE |
| **SSRF 防护与回环锁死** | `SafeUrlValidator`、`BuiltinMcpController` | 对自定义模型 URL 与外部 MCP 端点强校验 `http/https`，解析 DNS 阻断云元数据（`169.254.169.254` / `100.100.100.200`）、Docker 内网服务（`mysql`/`redis`/`qdrant`）与私网 IP；内置 MCP 端点仅放行本机回环调用 |
| **路由分级 Redis Lua 滑动窗口限流** | `RateLimitFilter` | 单次 RTT 执行 ZSET 滑动窗口 Lua 脚本（`ZREMRANGEBYSCORE + ZCARD + ZADD + PEXPIRE`），按 `auth`（IP 级 10/min 防爆破）、`eval`（6/min 防刷费）、`chat`（30/min）分级隔离限流，返回 `X-RateLimit-Policy / Limit / Remaining / Retry-After`，Redis 异常时 Fail-Open |
| **身份认证、加密与缓存治理** | `JwtAuthFilter`、`CryptoUtil`、`HistoryService` | 无状态 HS256 JWT + Redis `jti` 登出黑名单；模型 API Key 使用 **AES-256-GCM**（12B 随机 IV + 128-bit Tag）加密落库；`GlobalExceptionHandler` 对 500 异常脱敏仅返 `TraceId`；会话历史上下文见下节说明 |

### 4.1 历史会话上下文与记忆预算

`HistoryService` 负责把多轮对话历史安全地装配进 Prompt，缓存、过滤与预算三者协同如下：

- **Redis 热缓存与严格排除过滤协同**：会话上下文按 `limit` 维度缓存在 Redis Hash（`agent:ctx:session:<sessionId>`）；读取时先取缓存候选，再在读取路径上严格按 `id < excludeMessageId` 过滤，排除当前轮尚未持久化的提问——**缓存本身不承担排除语义**，`excludeMessageId` 过滤与字符预算都在读取时应用，因此缓存窗口跨回合复用也不会把当前提问重复注入 Prompt。带 `excludeMessageId` 的裁剪读取不回写共享 `limit` 缓存字段（`buildHistory` 内仅当 `excludeMessageId == null` 才 `writeCache`），避免被排除裁剪后的快照污染后续非排除读取。
- **消息计数原子自增**：`ai_session.message_count` 由 SQL 原子更新 `COALESCE(message_count, 0) + 1` 完成，替代并发下的读-改-写，消除计数漂移。
- **字符滑窗预算**：历史窗口按 **16000 字符**预算截断（单条注入消息上限 2000 字符），始终保留最近一轮；缓存变更时 `O(1)` 精确 `DEL` 淘汰，严禁 `KEYS *`。
- **归属纵深校验**：创建会话、追加消息、读取历史等路径逐层校验会话 `user_id` 与智能体归属（本人或内置智能体），越权访问直接拒绝。

---

## 5. 数据库设计概览（Flyway V1–V5）

全部表结构与覆盖索引由 Flyway 增量脚本管理（`backend/src/main/resources/db/migration/`），共 **16 张表 + V4 联合覆盖索引 + V5 Checkpoint 状态机表**：

- **认证与模型扩展**：`sys_user`、`ai_model_provider`、`ai_mcp_server`
- **智能体与多轮对话**：`ai_agent`（含 `approval_tools_json`）、`ai_session`、`ai_message`（持久化 `tool_calls_json`、`citations_json`、Token 用量与耗时；V4 覆盖索引 `idx_msg_user_role_tokens` 支撑零 `LONGTEXT` 回表聚合）
- **多租户知识库**：`ai_knowledge_base`、`ai_document`、`ai_chunk`（记录 Qdrant `point_id` 双向关联）
- **可观测与 HITL 审计**：`ai_tool_log`（V4 覆盖索引 `idx_tool_log_user_stats` 与 `idx_tool_log_backfill` 支撑 SQL 聚合下推与快速回填 `message_id`）、`ai_approval_request`
- **RAG 定量评测**：`ai_eval_dataset`、`ai_eval_case`（含 `reference_answer` 纯答案语料字段）、`ai_eval_run`
- **长周期 Checkpoint**：`ai_agent_checkpoint`（V5 迁移；`checkpoint_key` 唯一、`approval_id` 唯一索引、`(user_id, state, id)` 列表查询与 `idx_chk_expire` 清扫索引，持久化 7 态恢复状态机）
- **演示只读表**：`demo_city`（公共演示城市数据表）

---

## 6. 高可用容错、多级缓存与可观测性体系

- **多级缓存与防击穿**：`QwenEmbeddingService` 实现 **Caffeine L1（10m）+ Redis L2（24h）+ Single-Flight 请求合并**（50 并发冷查询仅触发 1 次上游 API 调用）；`DynamicChatModelFactory` 使用有界 Caffeine 池化复用 `ChatClient`。
- **语义检索缓存组件**：`SemanticSearchCache` 为独立 Spring Bean，已接入 `KnowledgeBaseService.search` 检索主链路（先 `lookup` 命中短路、检索完成后 `put` 回写）；提供精确文本短路 + 向量余弦相似度匹配（默认阈值 `0.96`、TTL 600s），按 `userId / kbIds / topK / scoreThreshold / mode` 分桶做租户硬隔离，Caffeine 有界容量 + LRU 淘汰；知识库删除、文档上传 / 删除 / 重试、异步入库收尾（含失败）与卡死恢复等变更点接入 `invalidateKb` 失效闭环；Embedding 异常一律降级为 miss 放行主流程，详见 [semantic-cache.md](./semantic-cache.md)。
- **熔断与重试（Resilience4j）**：`ResilienceConfig` 为 Stage-2 `gte-rerank-v2` 挂载计数滑动窗口 `CircuitBreaker`（失败率 ≥ 50% 跳闸后 `<1 ms` 降级回 Stage-1 RRF），为 `QwenEmbeddingService` 挂载指数退避随机抖动 `Retry`，全量指标自动绑定 Micrometer 暴露至 Prometheus，且实时熔断状态同步透出至 `/api/health`。
- **全链路 TraceId / SpanId 与指标**：`TraceIdFilter` 桥接活跃 Span 的 `traceId` / `spanId` 写入 MDC，且不破坏原 16 位 traceId header 兼容契约；暴露 `agent_tool_calls_total`、`agent_rag_search_duration_seconds`、`agent_embedding_cache_requests_total`、`agent_semantic_cache_requests_total`、`agent_rerank_fallback_total` 及 Resilience4j 标准指标；集成 `springdoc-openapi` 提供 Bearer JWT 调试界面。详细压测与微基准结果见 [performance.md](./performance.md)。
- **OpenTelemetry 分布式追踪层**：基于 Micrometer `ObservationRegistry` + `micrometer-tracing-bridge-otel` + OTLP exporter（默认 `OTLP_TRACING_ENABLED=false` 关闭导出，本地裸启动不连 Collector）。独立切面 [`AgentTracingAspect`](../backend/src/main/java/com/agent/platform/service/observability/AgentTracingAspect.java) 零侵入埋点 `agent.chat.turn` / `rag.search` / `llm.embedding` / `rag.rerank` / `llm.client.build` Span，只记录低基数标签（模型 / 供应商 / 条数），不挂 prompt 原文与 API Key；[`TracingContextConfig`](../backend/src/main/java/com/agent/platform/config/TracingContextConfig.java) 经 `BeanPostProcessor` 为 `ragIngestionExecutor` / `ragRetrievalExecutor` 注入 TaskDecorator，提交时快照 MDC 与父 `Observation`、池线程执行前还原、`finally` 恢复原 MDC，避免跨请求 traceId 串号。叠加 [`docker-compose.tracing.yml`](../docker-compose.tracing.yml) 后链路为 backend → otel-collector → Jaeger（`http://localhost:16686`），日志 pattern 带 `[%X{traceId:-},%X{spanId:-}]`，详见 [tracing.md](./tracing.md)。

---

## 7. 长周期 Agent Checkpoint 状态机

针对小时级 / 跨天 HITL 审批：待审批与待恢复的工具调用持久化到 `ai_agent_checkpoint`（V5 迁移），审批通过后由用户在恢复中心显式触发恢复，配合一次性 CAS 认领保证被批准的工具最多执行一次，且仅放行白名单纯只读内置工具。

```mermaid
stateDiagram-v2
    [*] --> WAITING_APPROVAL: createWaitingApproval
    WAITING_APPROVAL --> APPROVED_PENDING_RESUME: onApprovalResolved(approved=true)
    WAITING_APPROVAL --> REJECTED: onApprovalResolved(approved=false)
    WAITING_APPROVAL --> EXPIRED: sweep / expireIfStale (超 expire_at)
    APPROVED_PENDING_RESUME --> RESUMING: resumeApproved CAS 认领
    APPROVED_PENDING_RESUME --> EXPIRED: sweep / expireIfStale (超 expire_at)
    RESUMING --> RESUMED: 工具执行成功
    RESUMING --> RESUME_FAILED: 工具执行异常
    REJECTED --> [*]
    EXPIRED --> [*]
    RESUMED --> [*]
    RESUME_FAILED --> [*]
```

- **一次性 CAS 认领防重复执行**：`APPROVED_PENDING_RESUME → RESUMING` 更新带 `eq(state, APPROVED_PENDING_RESUME)` 条件，影响行数为 0 即抛 409 CONFLICT，并发 / 重复恢复请求被拒绝，工具方法不会被第二次调用。
- **只读工具白名单**：`RESUMABLE_TOOLS` 仅含 `executeReadOnlySql`、`calculate`、`queryCityInfo`、`getWeather`、`webSearch`、`getCurrentTime`、`inspectAnalyticsTables`；写工具 / MCP 工具不进 checkpoint（`createWaitingApproval` 返回 `null`）。
- **归属隔离与线程清理**：查询按 `user_id + checkpoint_key` 定位，他人 / 不存在记录抛 `NOT_FOUND`；恢复执行期间 `ToolContextHolder.bind(userId)` 绑定租户，`finally` 清理；定时清扫每 5 分钟批量将超期记录 CAS 为 `EXPIRED`。
- **HTTP 接口**：`GET /api/checkpoints?state=&limit=` 列表、`GET /api/checkpoints/{key}` 详情、`POST /api/checkpoints/{key}/resume` 恢复（重复恢复返回 409）；前端 `/checkpoints`「Checkpoint 恢复中心」页面与菜单已合入。
- **接线状态（如实说明）**：状态机、Service、REST 接口与前端恢复中心已落地；`HitlApprovalService` 内 `createWaitingApproval` / `onApprovalResolved` / `expireIfStale` 三处 HITL 主流程钩子已全部接入（含超时与 Pub/Sub/DB 对账终态同步，异常仅 warn 不阻断审批主流程），超期 `RESUMING`（10 分钟）CAS 清扫为 `RESUME_FAILED` 保证 at-most-once；当前也可在恢复中心手动触发白名单只读工具恢复，下一步为长流自动断点续传（尚不支持跨进程流式恢复）。详见 [agent-checkpoint.md](./agent-checkpoint.md)。
