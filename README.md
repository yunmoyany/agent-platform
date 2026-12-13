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

[界面预览](#界面预览) · [架构设计](./docs/architecture.md) · [RAG 评测报告](./docs/rag-evaluation.md) · [部署与开发指南](./docs/deployment.md) · [核心源码导航](#项目目录与核心源码导航)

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
| **高危工具调用不可控** | ReAct 流式拦截 + `CompletableFuture` **HITL 人工审批挂起/唤醒**（竞态安全 + 120s 超时回退） | [`ObservableToolCallback.java`](backend/src/main/java/com/agent/platform/tool/ObservableToolCallback.java) / [`HitlApprovalService.java`](backend/src/main/java/com/agent/platform/service/HitlApprovalService.java) |
| **RAG 效果黑盒难量化** | 异步多格式入库 + **两阶段混合检索（RRF 粗排 → `gte-rerank-v2` 精排）** + 24 题防偏置量化评测台 | [`KnowledgeBaseService.java`](backend/src/main/java/com/agent/platform/service/KnowledgeBaseService.java) / [`RagEvalService.java`](backend/src/main/java/com/agent/platform/service/RagEvalService.java) |
| **Prompt Injection 安全风险** | 自研递归下降算术解析器替代 SpEL 消除 RCE；Text-to-SQL 四重护栏（白名单表 / 禁 DDL / 禁注释 / `LIMIT 50`） | [`SafeMathEvaluator.java`](backend/src/main/java/com/agent/platform/common/SafeMathEvaluator.java) / [`SafeSqlValidator.java`](backend/src/main/java/com/agent/platform/common/SafeSqlValidator.java) |
| **多模型与外部工具难扩展** | 运行时动态构造 OpenAI 兼容 `ChatClient`；双向支持 **MCP 协议**（外部 Client 发现 + 内置 JSON-RPC 2.0 Server） | [`DynamicChatModelFactory.java`](backend/src/main/java/com/agent/platform/service/DynamicChatModelFactory.java) / [`McpClientService.java`](backend/src/main/java/com/agent/platform/service/McpClientService.java) |
| **链路黑盒与多租户串数据** | 全链路 MDC `TraceId` + 工具审计异步回填 `message_id` + Prometheus 指标；MySQL / Qdrant 双层 `user_id` 隔离 + AES-256-GCM 密钥加密 | [`TraceIdFilter.java`](backend/src/main/java/com/agent/platform/common/TraceIdFilter.java) / [`CryptoUtil.java`](backend/src/main/java/com/agent/platform/common/CryptoUtil.java) |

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
    FE["Vue 3.5 + Pinia + Element Plus<br/>Nginx :8080 (SSE 无缓冲反代)"] -->|"REST + Typed SSE (/api/*)"| BE["Spring Boot 3.5 + Spring AI 1.1 (:8083)<br/>JWT / Redis 限流 / TraceId MDC / ReAct 编排 / HITL"]
    BE -->|"动态多模型路由 (OpenAI 兼容)"| LLM["任意 OpenAI 兼容 LLM<br/>DeepSeek / 通义千问 / 智谱 / OpenAI / Ollama"]
    BE -->|"Embedding (1024d) + Rerank"| DASH["阿里云百炼 DashScope<br/>text-embedding-v4 + gte-rerank-v2"]
    BE -->|"SSE / Streamable HTTP"| MCP["外部 MCP Servers + 内置运维 MCP Server"]
    BE --> MySQL[("MySQL 8.0 (Flyway V1–V3)<br/>14 张业务 / 切片 / 审计 / 评测表")]
    BE --> Redis[("Redis 7<br/>Hash 会话缓存 / 限流 / JWT 黑名单 / 向量缓存")]
    BE --> Qdrant[("Qdrant v1.13<br/>1024d HNSW Cosine + 多租户 Payload 索引")]
```

> 完整的 ReAct + HITL 时序图、两阶段 RAG 检索流程图与 14 张数据库表设计，见 [**docs/architecture.md**](./docs/architecture.md)。

---

## 核心工程亮点

### 1. ReAct 流式编排与 HITL 人工审批机制
- **统一装饰器可观测拦截**：[`ObservableToolCallback`](backend/src/main/java/com/agent/platform/tool/ObservableToolCallback.java) 统一包装内置 `@Tool`、动态 RAG 工具与外部 MCP 工具，通过 Project Reactor `Sinks.Many` + `Schedulers.boundedElastic()` 实时推送结构化 SSE 事件流（`meta / tool_start / approval_required / approval_resolved / tool_end / citation / token / done / error`），避免阻塞 Web 事件循环。
- **竞态安全的挂起与唤醒**：命中 Agent 高危审批清单（如受控 Text-to-SQL 或外部 MCP 工具）时，[`HitlApprovalService`](backend/src/main/java/com/agent/platform/service/HitlApprovalService.java) 落库 `ai_approval_request` 并通过 `CompletableFuture` 挂起工具执行线程；前端实时渲染「同意 / 拒绝」审批卡片，审批回调不直接删除 `pending` 条目而由 `awaitDecision` 的 `finally` 统一清理，彻底消除并发竞态与内存泄漏。
- **上下文防重复与 Redis `O(1)` 缓存治理**：[`HistoryService`](backend/src/main/java/com/agent/platform/service/HistoryService.java) 严格按 `id < currentUserMsgId` 加载滑窗历史消息，根治当前提问重复注入 Prompt 问题；热会话上下文采用 **Redis Hash** 缓存，变更时执行 `O(1)` 精确 `DEL`，杜绝生产禁用命令 `KEYS *`。

### 2. 两阶段异步混合 RAG 与防偏置量化评测台
- **异步多格式入库管道**：支持 `.txt / .md / .pdf / .docx` 上传（Apache PDFBox 3 + POI 5），通过独立 `@Async("ragIngestionExecutor")` 线程池（`CallerRunsPolicy` + 30s 优雅停机）执行「结构化滑窗切分 → 千问 `text-embedding-v4` 1024 维自动 `<=10` 微批向量化 → Qdrant HNSW + MySQL 双写」，支持失败文档幂等重试与三端级联清理。
- **两阶段检索引擎**：
  - **Stage-1 粗排**：Qdrant HNSW 向量检索（配合 Redis 24h SHA-256 查询向量缓存 + 多租户 Payload 过滤）与 MySQL 词法检索（ASCII 技术词优先提取 + 中英文停用词过滤）通过加权 RRF（`0.7/0.3, k=60`）融合召回 Top-10。
  - **Stage-2 精排**：[`QwenRerankService`](backend/src/main/java/com/agent/platform/service/QwenRerankService.java) 调用阿里云百炼 **`gte-rerank-v2`** 交叉编码器对 `(query, passage)` 联合重打分输出 Top-K，异常时自动无缝降级回 Stage-1 RRF。
- **防泄露、消偏置量化评测台**：内置 24 题 Java 全栈与 RAG 基准集（[`JavaBenchmark`](backend/src/main/java/com/agent/platform/service/JavaBenchmark.java)），支持**纯参考答案语料导出（防题干泄露）**与**奇偶交替冷启动（消除 Redis 缓存偏置）**。清空缓存后 24 切片公平实测演进对比（Top-5，`threshold=0.25`，详见 [**docs/rag-evaluation.md**](./docs/rag-evaluation.md)）：

| 检索策略（迭代演进） | Recall@5 | MRR@5 | 平均耗时（公平交替实测） |
| :--- | :---: | :---: | :---: |
| Lexical Keyword（MySQL + 停用词过滤） | 83.3% | 0.7500 | 7 ms |
| Pure Vector（Qdrant HNSW + `text-embedding-v4` 1024d） | 100.0% | 1.0000 | 84 ms |
| Stage-1 Hybrid RRF（原始分词 → 停用词调优） | 100.0% | 0.9167 → 0.9306 | 79 ms |
| **Two-Stage Hybrid RRF + `gte-rerank-v2` 精排** | **100.0%** | **0.9792 (+0.0625)** | **168 ms** |

### 3. 多层安全护栏与多租户隔离
- **受控只读 Text-to-SQL**：[`SafeSqlValidator`](backend/src/main/java/com/agent/platform/common/SafeSqlValidator.java) 仅放行单条 `SELECT`，拦截注释符、堆叠查询、DDL/DML、时间盲注及敏感表（`sys_user` / `ai_model_provider`），严格校验 8 张白名单分析表并强制封顶 `LIMIT 50`。
- **防 SpEL RCE 算术引擎**：手写递归下降算术解析器 [`SafeMathEvaluator`](backend/src/main/java/com/agent/platform/common/SafeMathEvaluator.java)（严格字符白名单、限长 256、限深 32）替代 `SpelExpressionParser`，彻底消除 Prompt Injection 触发的远程代码执行风险。
- **认证、加密与限流**：Spring Security + 无状态 HS256 JWT（登出写入 Redis `jti` 黑名单）、Redis 按用户/IP 维度分钟级限流（Fail-Open）、模型 API Key 采用 **AES-256-GCM**（随机 12B IV + 128-bit Auth Tag）静态加密、全业务与 Qdrant Payload 严格按 `user_id` 隔离。

### 4. 动态多模型路由、MCP 协议、可观测与工程化
- **自由多模型接入**：[`DynamicChatModelFactory`](backend/src/main/java/com/agent/platform/service/DynamicChatModelFactory.java) 运行时按供应商动态构造 `ChatClient`，支持 DeepSeek / 通义千问 / 智谱 / OpenAI / 硅基流动 / 本地 Ollama / OneAPI 等任意 OpenAI 兼容端点，支持一键拉取 `/models` 列表、连通性探测与对话内热切换。
- **标准 MCP 双向实现**：[`McpClientService`](backend/src/main/java/com/agent/platform/service/McpClientService.java) 兼容 SSE 与 Streamable HTTP 外部工具发现与调用；同时内置开箱即用的标准 JSON-RPC 2.0 运维 MCP Server（[`/api/mcp-builtin/rpc`](backend/src/main/java/com/agent/platform/controller/BuiltinMcpController.java)）。
- **可观测与质量保障**：SLF4J MDC `TraceId` 贯穿日志与审计表（流结束按 `traceId` 回填 `message_id`）；暴露 Micrometer Prometheus 自定义指标（`agent_rag_search_duration_seconds`、`agent_tool_calls_total`）与 Swagger OpenAPI 3 UI；前端按需注册 `highlight.js/lib/core` 将 `ChatView` 主包压缩 **79.5%**（`1,133 kB → 232 kB`）；配套 GitHub Actions CI 与 **19 项后端 JUnit 5 + 3 项前端 Node 自动化单测**。

---

## 技术栈总览

| 分层 | 核心技术选型 |
| :--- | :--- |
| **后端核心** | Java 21、Spring Boot 3.5、Spring AI 1.1、Spring Security、Project Reactor (SSE) |
| **数据与检索引擎** | MySQL 8.0、MyBatis-Plus 3.5、Flyway、Redis 7、Qdrant v1.13 (HNSW)、DashScope (`text-embedding-v4` / `gte-rerank-v2`) |
| **文档解析与可观测** | Apache PDFBox 3、Apache POI 5、Micrometer + Prometheus、SpringDoc OpenAPI 3、SLF4J MDC |
| **前端工作台** | Vue 3.5、Pinia、Vue Router 4、Element Plus、Vite 6、markdown-it + DOMPurify + highlight.js |
| **工程化与部署** | Docker Compose（5 容器编排）、Nginx（SSE 无缓冲反代）、GitHub Actions CI、JUnit 5 + Mockito |

---

## 项目目录与核心源码导航

```text
agent-platform/
├── backend/                                # Spring Boot 3.5 + Java 21 后端
│   ├── src/main/java/com/agent/platform/
│   │   ├── common/                         # SafeSqlValidator / SafeMathEvaluator / CryptoUtil / RateLimitFilter / TraceIdFilter
│   │   ├── config/                         # AsyncConfig / BootstrapDataInitializer / OpenApiConfig / MyBatisPlusConfig
│   │   ├── controller/                     # Chat / Agent / Kb / Approval / Eval / ModelProvider / Mcp / BuiltinMcp / Log / Auth / Health
│   │   ├── security/                       # SecurityConfig / JwtAuthFilter / JwtUtil / AuthUser
│   │   ├── service/                        # ChatService / KnowledgeBaseService / QdrantClientService / QwenEmbeddingService /
│   │   │                                   # QwenRerankService / HybridSearchFusion / HitlApprovalService / RagEvalService /
│   │   │                                   # DynamicChatModelFactory / McpClientService / HistoryService / ToolLogService
│   │   └── tool/                           # AgentTools / ObservableToolCallback / ToolExecutionContext
│   ├── src/main/resources/db/migration/    # Flyway V1–V3 增量迁移脚本（14 张表）
│   └── src/test/java/                      # 19 项 JUnit 5 单元测试（HITL 并发 / 安全护栏 / RRF / 评测 / Redis Hash 缓存）
├── frontend/                               # Vue 3.5 + Vite 6 前端工作台
│   ├── src/views/                          # chat / agents / knowledge / eval / logs / settings / login
│   ├── src/components/                     # ProviderIcon（15 家模型供应商内联 SVG）
│   └── src/utils/                          # markdown（按需 highlight.js）/ evalExport + Node 单元测试
├── docs/                                   # 架构设计 / RAG 评测报告 / 部署开发文档 / UI 截图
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
# 后端单元测试（JUnit 5，共 19 项）
cd backend && mvn test

# 前端单元测试与生产构建（Node Test 3 项 + Vite Build）
cd frontend && npm ci && npm test && npm run build
```

---

## 演进路线（Architecture Evolution）

- **分布式 HITL 审批**：引入 Redis Pub/Sub 跨实例事件广播 + 乐观锁状态机，支持后端多副本水平扩展。
- **AST 级 SQL 安全校验**：基于 `jsqlparser` 解析语法树替代正则表提取，配合 MySQL 只读权限账号实现纵深防御。
- **原子滑动窗口限流**：将限流计数升级为 Redis Lua 脚本实现滑动窗口 / 令牌桶，消除临界突发流量。

---

## License

[MIT](./LICENSE)
