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

[界面预览](#界面预览) · [架构设计](./docs/architecture.md) · [RAG 评测报告](./docs/rag-evaluation.md) · [性能与容错报告](./docs/performance.md) · [部署与开发指南](./docs/deployment.md)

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
| **高危工具调用不可控** | ReAct 流式拦截 + **分布式 HITL 人工审批**（`CompletableFuture` + DB CAS 乐观锁 + **Redis Pub/Sub 跨节点唤醒** + SSE 断连自动取消） | [`ObservableToolCallback.java`](backend/src/main/java/com/agent/platform/tool/ObservableToolCallback.java) / [`HitlApprovalService.java`](backend/src/main/java/com/agent/platform/service/HitlApprovalService.java) |
| **RAG 效果黑盒与上游抖动雪崩** | 异步多格式入库 + **并发 Stage-1 混合粗排 → Stage-2 `gte-rerank-v2` 精排（Resilience4j 熔断 `<1ms` 降级）** + **Caffeine L1 / Redis L2 + Single-Flight 防击穿** + 24 题防偏置评测 | [`KnowledgeBaseService.java`](backend/src/main/java/com/agent/platform/service/KnowledgeBaseService.java) / [`QwenEmbeddingService.java`](backend/src/main/java/com/agent/platform/service/QwenEmbeddingService.java) / [`QwenRerankService.java`](backend/src/main/java/com/agent/platform/service/QwenRerankService.java) |
| **Prompt Injection / SSRF 安全风险** | **JSqlParser 5.2 AST 级只读 SQL 护栏 + 多租户行级 `WHERE` 自动重写**（防 `OR 1=1` 逃逸 + 5s 只读事务）；手写递归下降计算器防 SpEL RCE；**SSRF 护栏**阻断云元数据与内网 | [`SafeSqlValidator.java`](backend/src/main/java/com/agent/platform/common/SafeSqlValidator.java) / [`SafeMathEvaluator.java`](backend/src/main/java/com/agent/platform/common/SafeMathEvaluator.java) / [`SafeUrlValidator.java`](backend/src/main/java/com/agent/platform/common/SafeUrlValidator.java) |
| **高并发限流与多模型扩展** | **路由分级 Redis Lua ZSET 原子滑动窗口限流**（`auth` 10/min 防爆破 · `eval` 6/min 防刷费 · `chat` 30/min + Fail-Open）；运行时动态构造 OpenAI 兼容 `ChatClient`；双向 **MCP 协议**（Client + 回环内置 Server） | [`RateLimitFilter.java`](backend/src/main/java/com/agent/platform/common/RateLimitFilter.java) / [`DynamicChatModelFactory.java`](backend/src/main/java/com/agent/platform/service/DynamicChatModelFactory.java) / [`McpClientService.java`](backend/src/main/java/com/agent/platform/service/McpClientService.java) |
| **链路黑盒与多租户隔离** | 全链路 MDC `TraceId` + **Flyway V4 覆盖索引 SQL 聚合下推** + Prometheus（含熔断/缓存指标）；MySQL / Qdrant / Text-to-SQL 三层隔离 + AES-256-GCM 加密 | [`ToolLogService.java`](backend/src/main/java/com/agent/platform/service/ToolLogService.java) / [`ResilienceConfig.java`](backend/src/main/java/com/agent/platform/config/ResilienceConfig.java) / [`CryptoUtil.java`](backend/src/main/java/com/agent/platform/common/CryptoUtil.java) |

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
    BE --> MySQL[("MySQL 8.0 (Flyway V1–V3)<br/>14 张业务 / 切片 / 审计 / 评测表")]
    BE --> Redis[("Redis 7<br/>Lua 滑动窗口 / PubSub 唤醒 / Hash 缓存 / JWT 黑名单 / 向量缓存")]
    BE --> Qdrant[("Qdrant v1.13<br/>1024d HNSW Cosine + 多租户 Payload 索引")]
```

> 完整的分布式 HITL 时序图、AST 多租户 SQL 重写机制、两阶段并发 RAG 管道与 14 表设计，见 [**docs/architecture.md**](./docs/architecture.md)。

---

## 核心工程亮点

### 1. ReAct 流式编排与分布式 HITL 人工审批机制
- **统一装饰器与断连资源回收**：[`ObservableToolCallback`](backend/src/main/java/com/agent/platform/tool/ObservableToolCallback.java) 统一拦截内置 `@Tool`、RAG 与 MCP 工具调用，基于 Project Reactor `Sinks.Many` + `Schedulers.boundedElastic()` 推送结构化 SSE 事件流。[`ChatService`](backend/src/main/java/com/agent/platform/service/ChatService.java) 通过 `doOnCancel(upstream::dispose)` + `AtomicBoolean` 幂等守卫，在用户点击「停止」或断连时即时中断上游 LLM 流并释放挂起线程，防止 Token 浪费与线程泄漏。
- **分布式 HITL 审批（DB CAS + Redis Pub/Sub）**：命中 Agent 高危审批清单时，[`HitlApprovalService`](backend/src/main/java/com/agent/platform/service/HitlApprovalService.java) 先注册 `CompletableFuture` 再写库（建立 happens-before 消除极速回调的唤醒丢失竞态）；审批接口通过数据库条件更新（`WHERE id=? AND user_id=? AND status='PENDING'`）实现 **CAS 防并发重复审批**，并经 [`RedisPubSubConfig`](backend/src/main/java/com/agent/platform/config/RedisPubSubConfig.java) 向 `agent:hitl:resolved` 频道广播，支持后端多副本集群跨节点唤醒。
- **上下文防重复与 Redis `O(1)` 缓存淘汰**：[`HistoryService`](backend/src/main/java/com/agent/platform/service/HistoryService.java) 严格按 `id < currentUserMsgId` 加载滑窗历史，根治当前提问重复注入 Prompt 问题；会话上下文采用 **Redis Hash** 缓存，变更时 `O(1)` 直接 `DEL`，彻底杜绝生产禁用命令 `KEYS *`。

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
- **JSqlParser 5.2 AST 级 Text-to-SQL 护栏 + 多租户行级自动重写**：[`SafeSqlValidator`](backend/src/main/java/com/agent/platform/common/SafeSqlValidator.java) 深度遍历整棵 SQL AST（涵盖子查询、`UNION`、`WITH` CTE），彻底阻断非 `SELECT`、加锁读（`FOR UPDATE`）、跨库/系统 Schema（`mysql.user` / `information_schema`）、高危函数（`SLEEP` / `BENCHMARK` / `LOAD_FILE`）与深分页 DoS（`OFFSET > 1000`）；对全部 7 张多租户分析表自动注入括号包裹的行级隔离条件 `(orig_where) AND <alias>.user_id = ?`（彻底防 `OR 1=1` 优先级逃逸），并由 [`AgentTools`](backend/src/main/java/com/agent/platform/tool/AgentTools.java) 在 `readOnly = true, timeout = 5s` 的只读事务中执行（租户 ID 经 [`ToolContextHolder`](backend/src/main/java/com/agent/platform/tool/ToolContextHolder.java) `try/finally` 强清理）。
- **防 SpEL RCE & SSRF 双重防线**：手写递归下降算术解析器 [`SafeMathEvaluator`](backend/src/main/java/com/agent/platform/common/SafeMathEvaluator.java) 替代 `SpelExpressionParser` 彻底消除 RCE；[`SafeUrlValidator`](backend/src/main/java/com/agent/platform/common/SafeUrlValidator.java) 拦截云元数据（`169.254.169.254` / `100.100.100.200`）、Docker 内网服务（`mysql`/`redis`/`qdrant`）及非法协议，内置 MCP 端点严格限制仅本机回环调用。
- **路由分级原子滑动窗口限流与密钥加密**：[`RateLimitFilter`](backend/src/main/java/com/agent/platform/common/RateLimitFilter.java) 通过单次 RTT **Redis Lua ZSET 滑动窗口脚本**实现多路由分级限流（`auth` 登录/注册 IP 级 10/min 防爆破、`eval` 评测任务 6/min 防刷费、`chat` 对话 30/min，输出标准 `X-RateLimit-Policy / Limit / Remaining / Retry-After` 响应头，Redis 异常 Fail-Open）；全写接口配置 `@Valid` Bean Validation 防空参异常；无状态 HS256 JWT 配合 Redis `jti` 登出黑名单；模型 API Key 经 **AES-256-GCM**（随机 12B IV + 128-bit Auth Tag）静态加密存储。

### 4. 动态多模型路由、MCP 协议、可观测与工程化
- **自由多模型接入与客户端池化**：[`DynamicChatModelFactory`](backend/src/main/java/com/agent/platform/service/DynamicChatModelFactory.java) 通过有界 Caffeine 缓存按 `(endpoint, apiKeyDigest, model, temperature)` 池化复用 `ChatClient`，支持 DeepSeek / 通义千问 / 智谱 / OpenAI / 本地 Ollama 等任意 OpenAI 兼容接口（一键拉取 `/models`、连通性探测、对话内热切换）；[`McpClientService`](backend/src/main/java/com/agent/platform/service/McpClientService.java) 兼容 SSE / Streamable HTTP 外部工具发现，内置回环运维 MCP Server（[`/api/mcp-builtin/rpc`](backend/src/main/java/com/agent/platform/controller/BuiltinMcpController.java)）。
- **可观测、SQL 下推与基准验证**：SLF4J MDC `TraceId`（防 CRLF 日志注入）贯穿日志、脱敏响应与工具审计表；[`ToolLogService`](backend/src/main/java/com/agent/platform/service/ToolLogService.java) 配合 Flyway V4 联合覆盖索引执行 **MySQL 聚合下推**（零 `LONGTEXT` 堆内存读取）；暴露 Micrometer Prometheus 指标（含 Resilience4j 熔断/重试与缓存分级命中率），并配套 [`ops/`](./ops) Prometheus 采集配置、告警规则与 Grafana 看板模板；容器采用非 root 运行 + 优雅停机 + Nginx 安全头；前端按需注册 `highlight.js/lib/core`（`ChatView` 主包压缩 **79.5%**）并按需裁剪 `@element-plus/icons-vue`（293 → 40 个图标，首屏再降 **134 kB**）；配套 GitHub Actions CI、[**Java 21 性能基准报告**](./docs/performance.md) 与 **45 项后端 JUnit 5/MockMvc + 3 项前端 Node 自动化测试**。

---

## 技术栈总览

| 分层 | 核心技术选型 |
| :--- | :--- |
| **后端核心** | Java 21、Spring Boot 3.5、Spring AI 1.1、Spring Security、Project Reactor (SSE)、JSqlParser 5.2、Resilience4j 2.3、Caffeine 3 |
| **数据与检索引擎** | MySQL 8.0、MyBatis-Plus 3.5、Flyway、Redis 7（Lua / PubSub / Hash）、Qdrant v1.13 (HNSW)、DashScope (`text-embedding-v4` / `gte-rerank-v2`) |
| **文档解析与可观测** | Apache PDFBox 3、Apache POI 5、Micrometer + Prometheus、SpringDoc OpenAPI 3、SLF4J MDC |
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
│   │   ├── config/                         # AsyncConfig (双线程池) / ResilienceConfig / RedisPubSubConfig / BootstrapDataInitializer / OpenApiConfig
│   │   ├── controller/                     # Chat / Agent / Kb / Approval / Eval / ModelProvider / Mcp / BuiltinMcp / Log / Auth / Health
│   │   ├── security/                       # SecurityConfig / JwtAuthFilter / JwtUtil / AuthUser
│   │   ├── service/                        # ChatService / HitlApprovalService (CAS+PubSub) / KnowledgeBaseService (并发两阶段 RAG) /
│   │   │                                   # QwenEmbeddingService (L1/L2+SingleFlight) / QwenRerankService (CircuitBreaker) /
│   │   │                                   # DynamicChatModelFactory (Caffeine 池化) / QdrantClientService / HybridSearchFusion /
│   │   │                                   # RagEvalService / McpClientService / HistoryService / ToolLogService (SQL 下推)
│   │   └── tool/                           # AgentTools (只读事务 SQL) / ObservableToolCallback / ToolContextHolder / ToolExecutionContext
│   ├── src/main/resources/db/migration/    # Flyway V1–V4 增量迁移脚本（14 张表 + V4 覆盖索引）
│   └── src/test/java/                      # 45 项 JUnit 5 + MockMvc 集成与微基准测试（Single-Flight / 熔断 / AST 多租户 / 分级 Lua 限流 / 分布式 HITL / SSRF / Log Forging）
├── frontend/                               # Vue 3.5 + Vite 6 前端工作台
│   ├── src/views/                          # chat / agents / knowledge / eval / logs / settings / login
│   ├── src/components/                     # ProviderIcon（15 家模型供应商内联 SVG）
│   └── src/utils/                          # markdown（按需 highlight.js）/ evalExport + 3 项 Node 单元测试
├── ops/                                    # Prometheus 采集配置 / 告警规则 (alert-rules.yml) / Grafana 监控看板 JSON
├── docs/                                   # 架构设计 / RAG 评测报告 / 性能基准报告 / 部署开发文档 / UI 截图
│   └── images/                             # chat-hitl.png / rag-eval.png / observability-logs.png / models-mcp.png
├── .github/workflows/ci.yml                # 后端测试 + 前端测试构建 + Compose 校验 CI
├── docker-compose.yml                      # MySQL 8 + Redis 7 + Qdrant + Backend + Frontend 一键编排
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
# 后端单元测试、MockMvc 集成测试与微基准（JUnit 5，共 45 项）
cd backend && mvn test

# 前端单元测试与生产构建（Node Test 3 项 + Vite Build）
cd frontend && npm ci && npm test && npm run build
```

---

## 演进路线（Next Horizon）

- **长周期 Agent Checkpoint 状态机**：针对小时级跨天人工审批，将 ReAct 对话上下文持久化为可恢复 Checkpoint，避免长时间占用等待线程。
- **数据库账号级权限分离**：在应用层 AST 只读校验与只读事务之外，为 Text-to-SQL 独立配置仅具白名单表 `SELECT` 权限的专属数据源。
- **OpenTelemetry 分布式追踪与语义缓存**：接入 OTLP Span 导出串联前端 → 网关 → 模型/Qdrant 耗时瀑布图，并引入基于向量相似度的 Semantic Response Cache。

---

## License

[MIT](./LICENSE)
