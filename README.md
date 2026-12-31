<div align="center">

# Agent Platform

**生产级全栈可观测 AI 智能体与两阶段混合 RAG 平台**

[![CI](https://github.com/yunmoyany/agent-platform/actions/workflows/ci.yml/badge.svg)](https://github.com/yunmoyany/agent-platform/actions/workflows/ci.yml)
![Java](https://img.shields.io/badge/Java-21-007396?logo=openjdk&logoColor=white)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.5-6DB33F?logo=springboot&logoColor=white)
![Spring AI](https://img.shields.io/badge/Spring%20AI-1.1-6DB33F)
![Qdrant](https://img.shields.io/badge/Qdrant-HNSW%201024d-DC244C)
![Vue](https://img.shields.io/badge/Vue-3.5-4FC08D?logo=vuedotjs&logoColor=white)
![Docker](https://img.shields.io/badge/Docker-Compose-2496ED?logo=docker&logoColor=white)
![License](https://img.shields.io/badge/License-MIT-blue.svg)
![Version](https://img.shields.io/badge/version-v2.9-6DB33F)

[界面预览](#界面预览) · [架构设计](./docs/architecture.md) · [RAG 评测报告](./docs/rag-evaluation.md) · [性能与容错报告](./docs/performance.md) · [部署与开发指南](./docs/deployment.md) · [Text-to-SQL 只读数据源](./docs/readonly-sql.md) · [语义检索缓存](./docs/semantic-cache.md) · [分布式追踪](./docs/tracing.md) · [Checkpoint 恢复中心](./docs/agent-checkpoint.md) · [运维手册](./docs/ops-runbook.md) · [契约校验报告](./docs/contract-audit-report.md) · [环境配置审计](./docs/env-config-audit.md) · [代码沙箱](./docs/code-sandbox.md)

<br />

<img src="./docs/images/chat-hitl.png" alt="Agent Platform ReAct 流式编排、RAG 溯源与 HITL 人工审批" width="96%" />

<sub>ReAct 工具流式编排 · 两阶段混合 RAG 片段溯源 · 高危只读 Text-to-SQL 实时 HITL 挂起审批卡片</sub>

</div>

---

## 项目简介

**Agent Platform** 是一套基于 **Java 21 + Spring Boot 3.5 + Spring AI 1.1 + MySQL 8.0 + Redis 7 + Qdrant + Vue 3.5** 构建的多租户 AI 智能体与企业知识库工作台。

项目围绕 **大模型应用生产落地中的 5 大工程痛点** 进行端到端架构设计，不依赖黑盒外部编排框架，所有核心机制均可直接溯源到清晰、可测试的 Java 工程实现：

| 生产落地痛点 | 本项目工程解法 | 核心源码 |
| :--- | :--- | :--- |
| **高危工具调用不可控** | ReAct 流式拦截 + **分布式 HITL 人工审批**（`CompletableFuture` + DB CAS 乐观锁 + **Redis Pub/Sub 跨节点唤醒** + 2s 分段等待 DB 状态对账兜底 + SSE 断连/流错误主动取消挂起审批） | [`ObservableToolCallback.java`](backend/src/main/java/com/agent/platform/tool/ObservableToolCallback.java) / [`HitlApprovalService.java`](backend/src/main/java/com/agent/platform/service/HitlApprovalService.java) |
| **RAG 效果黑盒与上游抖动雪崩** | 异步多格式入库 + **并发 Stage-1 混合粗排 → Stage-2 `gte-rerank-v2` 精排（Resilience4j 熔断 `<1ms` 降级）** + **Caffeine L1 / Redis L2 + Single-Flight 防击穿** + 24 题防偏置评测 | [`KnowledgeBaseService.java`](backend/src/main/java/com/agent/platform/service/KnowledgeBaseService.java) / [`QwenEmbeddingService.java`](backend/src/main/java/com/agent/platform/service/QwenEmbeddingService.java) / [`QwenRerankService.java`](backend/src/main/java/com/agent/platform/service/QwenRerankService.java) |
| **Prompt Injection / SSRF 安全风险** | **JSqlParser 5.2 AST 级只读 SQL 护栏 + 多租户行级 `WHERE` 自动重写**（防 `OR 1=1` 逃逸 + 5s 只读事务）+ **数据库层专属只读账号最小 SELECT 授权**（8 张白名单表，隔离 `sys_user` 与模型 Key 表）；手写递归下降计算器防 SpEL RCE；**SSRF 护栏**阻断云元数据与内网 | [`SafeSqlValidator.java`](backend/src/main/java/com/agent/platform/common/SafeSqlValidator.java) / [`SafeMathEvaluator.java`](backend/src/main/java/com/agent/platform/common/SafeMathEvaluator.java) / [`SafeUrlValidator.java`](backend/src/main/java/com/agent/platform/common/SafeUrlValidator.java) / [`SqlToolDataSourceConfig.java`](backend/src/main/java/com/agent/platform/config/SqlToolDataSourceConfig.java) |
| **高并发限流与多模型扩展** | **路由分级 Redis Lua ZSET 原子滑动窗口限流**（`auth` 10/min 防爆破 · `eval` 6/min 防刷费 · `chat` 30/min + Fail-Open）；运行时动态构造 OpenAI 兼容 `ChatClient`；双向 **MCP 协议**（Client + 回环内置 Server） | [`RateLimitFilter.java`](backend/src/main/java/com/agent/platform/common/RateLimitFilter.java) / [`DynamicChatModelFactory.java`](backend/src/main/java/com/agent/platform/service/DynamicChatModelFactory.java) / [`McpClientService.java`](backend/src/main/java/com/agent/platform/service/McpClientService.java) |
| **链路黑盒与多租户隔离** | 全链路 MDC `TraceId` / `SpanId` + **OpenTelemetry OTLP 分布式追踪**（AOP 切面埋点 + 线程池 MDC/Observation 传播，默认关闭按需开启）+ **Flyway V4 覆盖索引 SQL 聚合下推** + Prometheus（含熔断/缓存指标）；MySQL / Qdrant / Text-to-SQL 三层隔离 + AES-256-GCM 加密 | [`ToolLogService.java`](backend/src/main/java/com/agent/platform/service/ToolLogService.java) / [`ResilienceConfig.java`](backend/src/main/java/com/agent/platform/config/ResilienceConfig.java) / [`CryptoUtil.java`](backend/src/main/java/com/agent/platform/common/CryptoUtil.java) / [`AgentTracingAspect.java`](backend/src/main/java/com/agent/platform/service/observability/AgentTracingAspect.java) |

---

## v2.9 本次研发迭代

### ① 稳定性与安全加固（已随当前 main 落地）

- **HITL 挂起线程可靠性**：SSE 客户端断连或模型流报错时，主动取消当前会话尚未决议的挂起审批并释放被阻塞的工具线程，不再干等 120s 超时；审批等待改为 **2 秒分段 `future.get` + 定期 DB 状态对账**——Redis Pub/Sub 作为主实时通道，DB 对账兜底防止消息丢失/跨节点唤醒丢失；`ai_approval_request` 状态 CAS（`WHERE id=? AND user_id=? AND status='PENDING'`）语义保持不变。
- **会话与归属纵深校验**：会话、智能体归属在创建会话、追加消息、读取历史等路径逐层校验；`message_count` 改为 SQL 原子自增（`COALESCE(message_count,0)+1`），消除并发读-改-写计数漂移；历史上下文按 **16000 字符滑窗预算** 截断（单条消息上限 2000 字符），当前提问不会被重复注入。
- **前端审计修复（B-01 ~ B-14）**：组件卸载 / 切换会话时 abort 在途 SSE 流并吞掉 rejection，流代次与请求序号守卫防止旧响应串扰；登录回跳与 401 跳转经站内路径白名单校验（防开放重定向）；加载历史消息后按 `sessionId + toolName` 恢复待审批 HITL 卡片；外链 `target=_blank` 补 `rel="noopener noreferrer"`，DOMPurify URI 白名单拦截 `javascript:` / `data:`；`ElMessageBox` 取消/关闭静默捕获。
- **结构化脱敏错误**：模型 / MCP / RAG 等上游异常以 `[MCP_ERROR]` / `[RAG_ERROR]` 等前缀结构化回传，完整堆栈仅留在审计日志。

### ② 新特性

- **Text-to-SQL 数据库账号级权限分离与专属只读数据源**（详见 [**docs/readonly-sql.md**](./docs/readonly-sql.md)）：在应用层 AST 校验之外，为 SQL 工具装配独立 Hikari 只读连接池与专属 MySQL 账号 `agent_readonly`，仅对白名单 8 张分析/演示表授予 `SELECT`，不可访问 `sys_user`（密码哈希）与 `ai_model_provider`（加密密钥列）。部署要点：
  1. **新容器（空数据卷）**：MySQL 首启自动执行 [`ops/mysql/init/01-readonly-user.sql`](ops/mysql/init/01-readonly-user.sql) 建号授权；**已有数据卷**需手动执行 [`ops/mysql/provision-readonly-user.sql`](ops/mysql/provision-readonly-user.sql)；
  2. `.env` 配置 `SQL_READONLY_DB_USERNAME` / `SQL_READONLY_DB_PASSWORD`（未配置专用账号时安全回退主数据源只读模式）；
  3. 验证授权：`SHOW GRANTS FOR 'agent_readonly'@'%';` 应仅列出 8 张白名单表的 `SELECT`。
- **语义检索缓存组件**（详见 [**docs/semantic-cache.md**](./docs/semantic-cache.md)）：独立 Spring Bean，已接入检索主链路——`KnowledgeBaseService.search()` 先 `lookup` 命中短路、真实检索完成后 `put` 回写；支持精确文本短路 + 向量余弦相似度匹配（默认阈值 `0.96`、TTL 600s）；按 `userId / kbIds / topK / scoreThreshold / mode` 分桶做租户硬隔离，Caffeine 有界容量 + TTL 过期，Embedding 异常一律降级为 miss 放行主流程；知识库删除、文档上传 / 删除 / 重试、异步入库收尾（含失败）与卡死恢复等变更点均已接入 `invalidateKb` 失效闭环；指标 `agent_semantic_cache_requests_total`（`result=hit/miss/bypass`），配置项前缀 `app.semantic-cache.*`（`enabled / ttl-seconds / similarity-threshold / max-entries / max-per-scope / cache-empty-results`）。
- **OpenTelemetry 分布式追踪**（详见 [**docs/tracing.md**](./docs/tracing.md)）：基于 Micrometer `ObservationRegistry` + `micrometer-tracing-bridge-otel` + OTLP exporter，AOP 切面零侵入埋点 `agent.chat.turn` / `rag.search` / `llm.embedding` / `rag.rerank` / `llm.client.build` 等 Span；`TracingContextConfig` 为 `ragIngestionExecutor` / `ragRetrievalExecutor` 注入 TaskDecorator，跨线程池快照并还原 MDC 与父 `Observation`，避免 traceId 串号；`TraceIdFilter` 桥接活跃 spanId 且不破坏原 16 位 traceId header 契约。OTLP 导出器默认关闭（`OTLP_TRACING_ENABLED=false`），按需用 `docker compose -f docker-compose.yml -f docker-compose.tracing.yml up -d --build` 拉起 Collector + Jaeger（UI `http://localhost:16686`），日志 pattern 带 `[%X{traceId:-},%X{spanId:-}]`。
- **长周期 Agent Checkpoint 状态机**（详见 [**docs/agent-checkpoint.md**](./docs/agent-checkpoint.md)）：7 态持久化状态机（`WAITING_APPROVAL / APPROVED_PENDING_RESUME / REJECTED / EXPIRED / RESUMING / RESUMED / RESUME_FAILED`）落库 `ai_agent_checkpoint`（Flyway V5 迁移）；`POST /api/checkpoints/{key}/resume` 一次性 CAS 认领防重复执行，仅放行 7 个白名单纯只读内置工具；前端 `/checkpoints`「Checkpoint 恢复中心」页面与菜单已合入。**HITL 主流程自动落 checkpoint 的钩子（创建审批 / 决议回调 / 超时对账清扫）已全自动接入（非阻断 try/catch 兜底）**，超期 `RESUMING`（10 分钟）由清扫器 CAS 终结为 `RESUME_FAILED` 防止重复执行；当前也可在恢复中心手动触发恢复。**长流断点续传 P1 已落地**：`ai_checkpoint_stream` / `ai_checkpoint_event`（V6 迁移）持久化 SSE 事件序号（标准 `id: <seq>`），客户端断连后进入可配置宽限期（默认 5s），期间重连 `GET /api/chat/stream?resumeCheckpointKey=&lastSeq=` 仅回放 `seq > lastSeq` 的缺失事件并实时尾随原上游直到唯一 `done`；`POST /api/chat/stop` 显式停止并立即释放上游；前端 `ChatView` 自动退避续传。跨进程重启续写（P2）待实现。
- **Docker 隔离代码沙箱（Python）**（详见 [**docs/code-sandbox.md**](./docs/code-sandbox.md)）：`GET /api/sandbox/status` 查询能力与开关状态、`POST /api/sandbox/run` 运行代码（后端强制取登录态 `userId`，忽略伪造 userId）；默认 `app.sandbox.enabled=false` 安全关闭，容器以 `--network none --read-only --cap-drop ALL --security-opt no-new-privileges --user 65532:65532` 隔离执行，代码经 stdin 传入 `python -B -` 不拼命令行，带超时强制 `docker rm -f` 清理、stdout/stderr 截断、按用户限流与全局并发槽限制。前端 `/sandbox`「代码沙箱」面板已接入（纯文本插值防 XSS，关闭态友好提示且禁用运行，展示状态/退出码/耗时与截断标识）。

---

## 界面预览

<table>
  <tr>
    <td width="50%">
      <strong>1. ReAct 编排、RAG 引用溯源与 HITL 审批流</strong><br />
      <sub>实时渲染工具调用手风琴、知识库切片溯源标签与高危 SQL 人工放行卡片</sub><br /><br />
      <img src="./docs/images/chat-hitl.png" alt="ReAct 与 HITL 审批流" width="100%" />
    </td>
    <td width="50%">
      <strong>2. 两阶段 RAG 防偏置量化评测台</strong><br />
      <sub>支持纯参考答案语料导出与奇偶交替冷启动，直观对比 3 路 Recall@5 / MRR@5</sub><br /><br />
      <img src="./docs/images/rag-eval.png" alt="RAG 量化评测台" width="100%" />
    </td>
  </tr>
  <tr>
    <td width="50%">
      <strong>3. 全链路可观测与工具 / HITL 审计大盘</strong><br />
      <sub>聚合成功率、耗时、Token 消耗与 TraceId 追踪，支持工具日志与审批记录双视图</sub><br /><br />
      <img src="./docs/images/observability-logs.png" alt="可观测与工具审计台" width="100%" />
    </td>
    <td width="50%">
      <strong>4. 自由多模型接入与 MCP 协议扩展</strong><br />
      <sub>内置 15 家主流厂商预设与内联 SVG 图标，AES-256-GCM 静态加密与一键拉取 /models</sub><br /><br />
      <img src="./docs/images/models-mcp.png" alt="多模型路由与 MCP 扩展" width="100%" />
    </td>
  </tr>
</table>

---

## 系统架构

```mermaid
flowchart TB
    FE["Vue 3.5 + Pinia + Element Plus<br/>Nginx :8080 (SSE 无缓冲反代)"] -->|"REST + Typed SSE (/api/*)"| BE["Spring Boot 3.5 + Spring AI 1.1 (:8083)<br/>JWT / Lua 滑动窗口限流 / TraceId MDC / ReAct / 分布式 HITL"]
    BE -->|"动态多模型路由 (SSRF 校验)"| LLM["任意 OpenAI 兼容 LLM<br/>DeepSeek / 通义千问 / 智谱 / OpenAI / Ollama"]
    BE -->|"Embedding (1024d) + Rerank"| DASH["阿里云百炼 DashScope<br/>text-embedding-v4 + gte-rerank-v2"]
    BE -->|"SSE / Streamable HTTP (SSRF 校验)"| MCP["外部 MCP Servers + 内置回环运维 MCP"]
    BE --> MySQL[("MySQL 8.0 (Flyway V1–V5)<br/>15 张业务 / 切片 / 审计 / 评测 / Checkpoint 表")]
    BE --> Redis[("Redis 7<br/>Lua 滑动窗口 / PubSub 唤醒 / Hash 缓存 / JWT 黑名单 / 向量缓存")]
    BE --> Qdrant[("Qdrant v1.13<br/>1024d HNSW Cosine + 多租户 Payload 索引")]
```

> 完整的分布式 HITL 时序图、AST 多租户 SQL 重写机制、两阶段并发 RAG 管道、Checkpoint 状态机与 15 表设计，见 [**docs/architecture.md**](./docs/architecture.md)。

---

## 核心工程亮点

### 1. ReAct 流式编排与分布式 HITL 人工审批机制
- **统一装饰器与断连资源回收**：[`ObservableToolCallback`](backend/src/main/java/com/agent/platform/tool/ObservableToolCallback.java) 统一拦截内置 `@Tool`、RAG 与 MCP 工具调用，基于 Project Reactor `Sinks.Many` + `Schedulers.boundedElastic()` 推送结构化 SSE 事件流。[`ChatService`](backend/src/main/java/com/agent/platform/service/ChatService.java) 通过 `doOnCancel(upstream::dispose)` + `AtomicBoolean` 幂等守卫，在用户点击「停止」或断连时即时中断上游 LLM 流并释放挂起线程，防止 Token 浪费与线程泄漏。
- **分布式 HITL 审批（DB CAS + Pub/Sub + DB 对账兜底）**：命中 Agent 高危审批清单时，[`HitlApprovalService`](backend/src/main/java/com/agent/platform/service/HitlApprovalService.java) 先注册 `CompletableFuture` 再写库（建立 happens-before 消除极速回调的唤醒丢失竞态）；审批接口通过数据库条件更新（`WHERE id=? AND user_id=? AND status='PENDING'`）实现 **CAS 防并发重复审批**，并经 [`RedisPubSubConfig`](backend/src/main/java/com/agent/platform/config/RedisPubSubConfig.java) 向 `agent:hitl:resolved` 频道广播，支持后端多副本集群跨节点唤醒；等待期按 **2 秒分段 `future.get` + 定期 DB 状态对账**兜底，Pub/Sub 消息丢失或跨节点唤醒丢失时以库内决议状态为准；SSE 断连或模型流报错时 `cancelPending` 主动取消挂起审批并释放工具线程。
- **上下文防重复、原子计数与字符预算**：[`HistoryService`](backend/src/main/java/com/agent/platform/service/HistoryService.java) 严格按 `id < excludeMessageId` 加载滑窗历史（Redis 热缓存读出后再做排除过滤与预算裁剪），根治当前提问重复注入 Prompt 问题；`message_count` 由 SQL 原子自增，滑窗按 **16000 字符预算**截断（单条消息上限 2000 字符）；会话上下文采用 **Redis Hash** 缓存，变更时 `O(1)` 直接 `DEL`，彻底杜绝生产禁用命令 `KEYS *`。

### 2. 并发两阶段异步混合 RAG 与防偏置量化评测台
- **异步多格式入库管道**：支持 `.txt / .md / .pdf / .docx` 上传（Apache PDFBox 3 + POI 5），通过独立 `@Async("ragIngestionExecutor")` 线程池（`CallerRunsPolicy` + 30s 优雅停机）执行「结构化滑窗切分 → 千问 `text-embedding-v4` 1024 维自动 `<=10` 微批向量化 → Qdrant HNSW + MySQL 双写」，支持失败文档幂等重试与三端级联清理。
- **并发两阶段检索引擎**：
  - **Stage-1 并发粗排 + 多级缓存防击穿**：通过 `ragRetrievalExecutor` + `CompletableFuture` **并发执行** Qdrant HNSW 向量检索与 MySQL 停用词过滤词法检索。[`QwenEmbeddingService`](backend/src/main/java/com/agent/platform/service/QwenEmbeddingService.java) 内置 **Caffeine L1（10m）+ Redis L2（24h）多级缓存**、**Single-Flight 请求合并**（50 并发冷查询合并为 1 次上游调用，省 98% API 开销）及 Resilience4j 指数退避重试。
  - **Stage-2 精排与熔断保护**：[`QwenRerankService`](backend/src/main/java/com/agent/platform/service/QwenRerankService.java) 调用阿里云百炼 **`gte-rerank-v2`** 交叉编码器对 `(query, passage)` 联合打分，外层由 **Resilience4j CircuitBreaker** 保护，上游异常跳闸后 **`<1 ms` 快速降级**回 Stage-1 RRF，防止线程池雪崩（实时熔断状态暴露于 `/api/health` 与 Prometheus）。
- **防泄露、消偏置量化评测台**：内置 24 题 Java 全栈与 RAG 基准集（[`JavaBenchmark`](backend/src/main/java/com/agent/platform/service/JavaBenchmark.java)），支持**纯参考答案语料导出（防题干泄露）**与**奇偶交替冷启动（消除 Redis 缓存偏置）**。清空缓存后 24 切片公平实测演进对比（Top-5，`threshold=0.25`，详见 [**docs/rag-evaluation.md**](./docs/rag-evaluation.md)）：

| 检索策略（迭代演进） | Recall@5 | MRR@5 | 平均耗时（公平交替实测） |
| :--- | :---: | :---: | :---: |
| Lexical Keyword（MySQL + 停用词过滤） | 83.3% | 0.7500 | 7 ms |
| Pure Vector（Qdrant HNSW + `text-embedding-v4` 1024d） | 100.0% | 1.0000 | 84 ms |
| Stage-1 Hybrid RRF（原始分词 → 停用词调优） | 100.0% | 0.9167 → 0.9306 | 79 ms |
| **Two-Stage Hybrid RRF + `gte-rerank-v2` 精排** | **100.0%** | **0.9792 (+0.0625)** | **168 ms** |

### 3. 纵深安全护栏、Redis Lua 限流与多租户行级隔离
- **JSqlParser 5.2 AST 护栏 + 专属只读数据源账号隔离**：[`SafeSqlValidator`](backend/src/main/java/com/agent/platform/common/SafeSqlValidator.java) 深度遍历整棵 SQL AST（涵盖子查询、`UNION`、`WITH` CTE），彻底阻断非 `SELECT`、加锁读（`FOR UPDATE`）、跨库/系统 Schema（`mysql.user` / `information_schema`）、高危函数（`SLEEP` / `BENCHMARK` / `LOAD_FILE`）与深分页 DoS（`OFFSET > 1000`）；对多租户分析表自动注入括号包裹的行级隔离条件 `(orig_where) AND <alias>.user_id = ?`（彻底防 `OR 1=1` 优先级逃逸），并由 [`AgentTools`](backend/src/main/java/com/agent/platform/tool/AgentTools.java) 在 `readOnly = true, timeout = 5s` 的只读事务中执行（租户 ID 经 [`ToolContextHolder`](backend/src/main/java/com/agent/platform/tool/ToolContextHolder.java) `try/finally` 强清理）；数据库层另配专属只读账号 `agent_readonly` 与独立 Hikari 池，仅 8 张白名单表 `SELECT`，详见 [**docs/readonly-sql.md**](./docs/readonly-sql.md)。
- **防 SpEL RCE & SSRF 双重防线**：手写递归下降算术解析器 [`SafeMathEvaluator`](backend/src/main/java/com/agent/platform/common/SafeMathEvaluator.java) 替代 `SpelExpressionParser` 彻底消除 RCE；[`SafeUrlValidator`](backend/src/main/java/com/agent/platform/common/SafeUrlValidator.java) 拦截云元数据（`169.254.169.254` / `100.100.100.200`）、Docker 内网服务（`mysql`/`redis`/`qdrant`）及非法协议，内置 MCP 端点严格限制仅本机回环调用。
- **路由分级原子滑动窗口限流与密钥加密**：[`RateLimitFilter`](backend/src/main/java/com/agent/platform/common/RateLimitFilter.java) 通过单次 RTT **Redis Lua ZSET 滑动窗口脚本**实现多路由分级限流（`auth` 登录/注册 IP 级 10/min 防爆破、`eval` 评测任务 6/min 防刷费、`chat` 对话 30/min，输出标准 `X-RateLimit-Policy / Limit / Remaining / Retry-After` 响应头，Redis 异常 Fail-Open）；全写接口配置 `@Valid` Bean Validation 防空参异常；无状态 HS256 JWT 配合 Redis `jti` 登出黑名单；模型 API Key 经 **AES-256-GCM**（随机 12B IV + 128-bit Auth Tag）静态加密存储。

### 4. 动态多模型路由、MCP 协议、可观测与工程化
- **自由多模型接入与客户端池化**：[`DynamicChatModelFactory`](backend/src/main/java/com/agent/platform/service/DynamicChatModelFactory.java) 通过有界 Caffeine 缓存按 `(endpoint, apiKeyDigest, model, temperature)` 池化复用 `ChatClient`，支持 DeepSeek / 通义千问 / 智谱 / OpenAI / 本地 Ollama 等任意 OpenAI 兼容接口（一键拉取 `/models`、连通性探测、对话内热切换）；[`McpClientService`](backend/src/main/java/com/agent/platform/service/McpClientService.java) 兼容 SSE / Streamable HTTP 外部工具发现，内置回环运维 MCP Server（[`/api/mcp-builtin/rpc`](backend/src/main/java/com/agent/platform/controller/BuiltinMcpController.java)）。
- **可观测、SQL 下推与基准验证**：SLF4J MDC `TraceId` / `SpanId`（防 CRLF 日志注入）贯穿日志、脱敏响应与工具审计表，OpenTelemetry OTLP 链路追踪经 AOP 切面埋点并跨线程池传播上下文；[`ToolLogService`](backend/src/main/java/com/agent/platform/service/ToolLogService.java) 配合 Flyway V4 联合覆盖索引执行 **MySQL 聚合下推**（零 `LONGTEXT` 堆内存读取）；暴露 Micrometer Prometheus 指标（含 Resilience4j 熔断/重试、Embedding 多级缓存与语义缓存命中率），配套 [`ops/`](./ops) Prometheus 采集配置、4 条告警规则与 10 面板 Grafana 看板模板（含语义缓存请求量与命中率面板）；容器采用非 root 运行 + 优雅停机 + Nginx 安全头；前端按需注册 `highlight.js/lib/core`（`ChatView` 主包压缩 **79.5%**）、按需裁剪 `@element-plus/icons-vue`（293 → 40 个图标，首屏再降 **134 kB**），并经 Vite `manualChunks` 拆出 `vendor-vue` / `vendor-markdown` / `vendor-axios` / `element-plus-deps` 独立 chunk，`CheckpointsView` 懒加载独立分包；配套 GitHub Actions CI（后端测试、前端测试构建、运维配置校验、环境配置护栏 4 个 job）、[**Java 21 性能基准报告**](./docs/performance.md) 与 **415 项后端测试（JUnit 5 / MockMvc / 纯单元，覆盖对抗复现、红队、契约、Schema 与并发守护，87 个测试类）+ 前端 9 个 Node 原生单测文件 66 个用例（`npm test`）与 6 个 Vitest 单测文件 48 个用例（`npm run test:unit`）**。

---

## 技术栈总览

| 分层 | 核心技术选型 |
| :--- | :--- |
| **后端核心** | Java 21、Spring Boot 3.5、Spring AI 1.1、Spring Security、Project Reactor (SSE)、JSqlParser 5.2、Resilience4j 2.3、Caffeine 3 |
| **数据与检索引擎** | MySQL 8.0、MyBatis-Plus 3.5、Flyway、Redis 7（Lua / PubSub / Hash）、Qdrant v1.13 (HNSW)、DashScope (`text-embedding-v4` / `gte-rerank-v2`) |
| **文档解析与可观测** | Apache PDFBox 3、Apache POI 5、Micrometer Observation + OpenTelemetry OTLP 桥接 + Prometheus、SpringDoc OpenAPI 3、SLF4J MDC |
| **前端工作台** | Vue 3.5、Pinia、Vue Router 4、Element Plus、Vite 6、markdown-it + DOMPurify + highlight.js |
| **工程化与部署** | Docker Compose（5 容器编排）、Nginx（SSE 无缓冲反代）、GitHub Actions CI、JUnit 5 + Mockito |

---

## 项目目录与核心源码导航

```text
agent-platform/
├── backend/                                # Spring Boot 3.5 + Java 21 后端
│   ├── src/main/java/com/agent/platform/
│   │   ├── common/                         # SafeSqlValidator (AST) / SafeMathEvaluator / SafeUrlValidator (SSRF) /
│   │   │                                   # RateLimitFilter (Lua ZSET) / CryptoUtil (AES-GCM) / TraceIdFilter
│   │   ├── config/                         # AsyncConfig (双线程池) / ResilienceConfig / RedisPubSubConfig / SqlToolDataSourceConfig (只读池) /
│   │   │                                   # TracingContextConfig (OTel 线程池上下文传播) / CheckpointScheduleConfig / BootstrapDataInitializer / OpenApiConfig
│   │   ├── controller/                     # Chat / Agent / Kb / Approval / Eval / ModelProvider / Mcp / BuiltinMcp / Log / Auth / Health / AgentCheckpoint
│   │   ├── security/                       # SecurityConfig / JwtAuthFilter / JwtUtil / AuthUser
│   │   ├── service/                        # ChatService / HitlApprovalService (CAS+PubSub+DB 对账) / KnowledgeBaseService (并发两阶段 RAG + 语义缓存) /
│   │   │                                   # QwenEmbeddingService (L1/L2+SingleFlight) / QwenRerankService (CircuitBreaker) /
│   │   │                                   # DynamicChatModelFactory (Caffeine 池化) / QdrantClientService / HybridSearchFusion /
│   │   │                                   # RagEvalService / McpClientService / HistoryService / ToolLogService (SQL 下推) / SemanticSearchCache /
│   │   │                                   # AgentCheckpointService (7 态 CAS 认领) / observability/AgentTracingAspect (OTel 埋点切面)
│   │   └── tool/                           # AgentTools (只读事务 SQL) / ObservableToolCallback / ToolContextHolder / ToolExecutionContext
│   ├── src/main/resources/db/migration/    # Flyway V1–V5 增量迁移脚本（16 张表：V4 覆盖索引 + V5 Checkpoint 状态机表）
│   └── src/test/java/                      # 415 项 JUnit 5 + MockMvc + 纯单元测试（repro/repro2/redteam2 对抗、mvccontract 契约、schema 守护、AST 多租户、HITL/
│                                            # 只读账号授权 / 语义缓存 / SSRF / Log Forging / repro 对抗复现 / repro2 边界 / 并发压测 / schema 守护）
├── frontend/                               # Vue 3.5 + Vite 6 前端工作台
│   ├── src/views/                          # chat / agents / knowledge / eval / logs / settings / login / checkpoint (Checkpoint 恢复中心)
│   ├── src/components/                     # ProviderIcon（15 家模型供应商内联 SVG）
│   ├── src/utils/                          # markdown / evalExport / redirect / sseParser / checkpointMeta 等 + 9 个 Node 原生单测文件共 66 例（npm test）
│   └── tests/unit/                         # Vitest + jsdom 单元测试 6 文件 48 例（npm run test:unit）
├── ops/                                    # Prometheus 采集配置 / 告警规则 (alert-rules.yml) / Grafana 监控看板 JSON / OTel Collector 配置 / mysql/ 初始化授权 SQL / scripts/ 运维脚本
│   ├── mysql/                              # init/01-readonly-user.sql（空卷首启自动授权）/ provision-readonly-user.sql（已有数据卷手动授权）
│   └── scripts/                            # backup-mysql.sh / restore-mysql.sh / verify-readonly-user.sh / preflight-check.ps1
├── docs/                                   # 架构设计 / RAG 评测 / 性能基准 / 部署开发 / readonly-sql / semantic-cache / tracing / agent-checkpoint / 运维手册 / 审计报告 / UI 截图
│   ├── readonly-sql.md                     # Text-to-SQL 专属只读数据源与账号级权限分离
│   ├── semantic-cache.md                    # 语义响应缓存组件（分桶隔离 / 相似度匹配 / 失效与指标）
│   ├── tracing.md                          # OpenTelemetry OTLP 分布式追踪（切面埋点 / 异步传播 / Jaeger 查看）
│   ├── agent-checkpoint.md                 # Checkpoint 持久化状态机（7 态 CAS / 一次性认领 / 只读工具白名单 / 恢复中心）
│   ├── ops-runbook.md                       # 运维手册：备份恢复 / 只读账号自检 / 部署预检与常见故障排查
│   ├── contract-audit-report.md            # 全栈 API / 路由 / SSE 契约静态交叉校验报告
│   ├── env-config-audit.md                  # 环境变量 / Compose 配置一致性护栏审计
│   └── images/                             # chat-hitl.png / rag-eval.png / observability-logs.png / models-mcp.png
├── scripts/                                # check-contracts.mjs --strict / validate-env-compose.mjs --strict（CI 契约与配置护栏）
├── .github/workflows/ci.yml                # 后端测试 + 前端测试构建 + 运维配置校验 + 环境配置护栏 4 个 CI job
├── docker-compose.yml                      # MySQL 8 + Redis 7 + Qdrant + Backend + Frontend 一键编排
├── docker-compose.tracing.yml               # OTel Collector + Jaeger 追踪覆盖编排（按需叠加启动）
└── .env.example                            # 环境变量模板
```

---

## 快速启动

```bash
# 1. 复制环境变量模板，填入阿里云百炼 EMBEDDING_API_KEY 及安全密钥
cp .env.example .env

# 2. 一键构建并启动全部 5 个容器（MySQL 8 + Redis 7 + Qdrant + Backend + Frontend）
docker compose up -d --build

# 3. 检查服务健康状态
docker compose ps
```

| 入口 | 默认地址 | 说明 |
| :--- | :--- | :--- |
| **Web 工作台** | `http://localhost:8080` | 内置演示账号：`admin` / `admin123` |
| **聚合健康检查** | `http://localhost:8083/api/health` | 返回 MySQL / Redis / Qdrant / Embedding / Rerank 状态 |
| **Swagger API 文档** | `http://localhost:8083/swagger-ui/index.html` | 支持 Bearer JWT 在线调试全部接口 |
| **Prometheus 指标** | `http://localhost:8083/actuator/prometheus` | 暴露 JVM 与自定义业务指标 |

> 启动后进入左侧「模型与 MCP」即可添加任意 OpenAI 兼容模型（支持一键拉取 `/models` 与连通性测试）。更多预编译部署与本地开发说明见 [**docs/deployment.md**](./docs/deployment.md)。

---

## 本地测试

```bash
# 后端全量测试（当前 main 实测 415 个用例、0 失败 0 错误）
cd backend && mvn test

# 前端 Node 原生单测（npm test）+ Vitest + jsdom 单元测试（npm run test:unit）+ 生产构建
cd frontend && npm ci && npm test && npm run test:unit && npm run build
```

---

## 演进路线（Next Horizon）

- **Docker 隔离代码沙箱**（✅ 后端引擎 + 前端面板均已落地，默认安全关闭）：多层容器隔离与资源/超时/限流约束，前后端 API 契约一致并通过 `check-contracts.mjs` 交叉校验，见 [**docs/code-sandbox.md**](./docs/code-sandbox.md)。
- **长周期 Agent Checkpoint 状态机**（✅ 状态机 / REST / 前端恢复中心已落地，HITL 自动落库钩子已接入）：7 态持久化状态机 + 一次性 CAS 认领恢复白名单只读工具，已落 `ai_agent_checkpoint` 表（V5 迁移）；`createWaitingApproval` / `onApprovalResolved` / `expireIfStale` 三处 HITL 主流程钩子已全部接入主干，审批通过/决议/超时自动同步 Checkpoint 状态机，可在恢复中心续传。长流自动断点续传 P1 已落地（同进程断连宽限期续流 + 事件日志回放，尚不支持跨进程重启续写），见 [**docs/checkpoint-streaming-resume-design.md**](./docs/checkpoint-streaming-resume-design.md) 与 [**docs/agent-checkpoint.md**](./docs/agent-checkpoint.md)。
- **数据库账号级权限分离**（✅ 已完成）：在应用层 AST 只读校验与只读事务之外，为 Text-to-SQL 装配仅具 8 张白名单表 `SELECT` 权限的专属只读账号与独立连接池，见 [**docs/readonly-sql.md**](./docs/readonly-sql.md)。
- **语义检索缓存**（✅ 已接入检索主链路与失效闭环）：本地内存语义缓存（分桶租户隔离 + 余弦相似度匹配，默认阈值 0.96 / TTL 600s）已在 `KnowledgeBaseService.search` 命中短路并在知识库 / 文档变更点失效，Embedding 异常降级 miss 放行，见 [**docs/semantic-cache.md**](./docs/semantic-cache.md)。
- **OpenTelemetry 分布式追踪**（✅ 已完成，默认关闭按需开启）：Micrometer `ObservationRegistry` + OTel 桥接 + OTLP exporter，AOP 切面埋点对话 / 检索 / 向量化 / 精排 / 客户端构建 Span，线程池 MDC 与父 `Observation` 跨线程传播；叠加 `docker-compose.tracing.yml` 即可在 Jaeger 查看前端 → 后端 → 模型 / Qdrant 耗时瀑布图，见 [**docs/tracing.md**](./docs/tracing.md)。

---

## License

[MIT](./LICENSE)
