# 分布式追踪（OpenTelemetry · OTLP · Jaeger）

本文档说明 Agent Platform 的后端链路追踪能力：如何把「前端请求 → 网关/后端 → 模型 / RAG / 向量 / 精排」的耗时串成一条可在 Jaeger 中查看的瀑布图，以及默认关闭、按需开启的方式。

> 本能力通过 **Spring AOP + Micrometer Observation API + OpenTelemetry 桥接** 实现，**不改动** `ChatService`、`KnowledgeBaseService`、`QwenRerankService`、`AsyncConfig` 等业务类源码；埋点全部集中在独立的切面与配置类中。

---

## 1. 架构与数据流

```mermaid
flowchart LR
  FE[前端浏览器 / 上游网关] -->|HTTP traceparent / traestate (W3C)| BE[backend Spring Boot 3.5]
  BE -->|Observation| BR[Micrometer OTel Bridge]
  BR --> SDK[OpenTelemetry SDK 1.49]
  SDK -->|OTLP HTTP :4318| COL[otel-collector]
  COL -->|OTLP HTTP| JG[Jaeger All-in-One :16686]
  BE --> DB[(MySQL / Redis / Qdrant)]
  BE --> UP[外部对话 / 向量 / 精排 API]
```

- **入口观测**：Spring Boot 自动装配的 `ServerHttpObservationFilter` 为每个 HTTP 请求建立服务端 Span，默认使用 **W3C Trace Context** 传播（解析 `traceparent` / `tracestate` 请求头）。
- **业务埋点**：独立切面 `AgentTracingAspect` 围绕 RAG / 向量 / 精排 / 对话等方法创建分层 `Observation`，由 OTel 桥接翻译成 Span。
- **异步传播**：RAG 入库 / 召回线程池通过 `TaskDecorator` 把调用线程的 MDC、父 `Observation` 与当前 OpenTelemetry `Context` 快照传到池线程；任务结束后清理观测持有者、关闭 OTel `Scope`、还原 MDC，避免 traceId 串号与父子 Span 断链。
- **导出**：Span 经 OTLP 协议发往 Collector，再转发 Jaeger；本地无 Collector 时导出器默认关闭，不会发起连接、不刷报错日志。

---

## 2. 为什么默认关闭

OTLP 导出器默认 **关闭**（`OTLP_TRACING_ENABLED=false`）：

- 本地裸启动开发时并没有 Collector / Jaeger，若默认开启会在导出时尝试连接 `localhost:4318`，产生无意义的连接错误日志。
- 关闭导出器后，OpenTelemetry SDK 仍以轻量方式运行，本地 `ObservationRegistry` 与 Prometheus 指标照常工作；业务日志里的 `traceId` 仍由原有 `TraceIdFilter` 提供兼容的关联 ID。

> 开关属性均来自 Spring Boot 3.5.16 自动配置类（已核对本地 `spring-boot-actuator-autoconfigure` 字节码），不是猜测值：
>
> | 配置属性 | 环境变量 | 默认值 | 作用 |
> | :--- | :--- | :--- | :--- |
> | `management.tracing.enabled` | `TRACING_ENABLED` | `true` | 全局追踪开关；`false` 时 tracer 为 no-op |
> | `management.tracing.sampling.probability` | `TRACING_SAMPLING_PROBABILITY` | `0.1` | 头部采样概率（0.0–1.0） |
> | `management.otlp.tracing.export.enabled` | `OTLP_TRACING_ENABLED` | `false` | **OTLP 导出器开关**（关闭即不连接 Collector） |
> | `management.otlp.tracing.endpoint` | `OTLP_TRACING_ENDPOINT` | `http://localhost:4318/v1/traces` | OTLP HTTP 端点 |

---

## 3. 开启追踪（Docker Compose 覆盖）

基础 compose 不包含追踪组件；使用独立 override 文件一次性拉起 Collector + Jaeger，并把后端导出器打开：

```bash
docker compose -f docker-compose.yml -f docker-compose.tracing.yml up -d --build
```

链路（最简可靠链路）：

```
backend --OTLP HTTP--> otel-collector --OTLP HTTP--> jaeger
```

- **Collector**：`otel/opentelemetry-collector-contrib:0.119.0`，配置见 [`ops/otel-collector-config.yml`](../ops/otel-collector-config.yml)（OTLP receiver → memory_limits/batch 处理器 → debug + OTLP/HTTP 导出到 Jaeger）。
- **Jaeger**：`jaegertracing/all-in-one:1.62.0`，UI 地址 <http://localhost:16686>。
- override 文件 [`docker-compose.tracing.yml`](../docker-compose.tracing.yml) 仅新增 `otel-collector`、`jaeger` 两个服务，并为 `backend` 注入：
  - `OTLP_TRACING_ENABLED=true`
  - `OTLP_TRACING_ENDPOINT=http://otel-collector:4318/v1/traces`

> 不改动基础 `docker-compose.yml`；只跑基础 `docker compose up -d` 时追踪导出保持关闭。

---

## 4. 已埋点的业务 Span

| Span 名 | 切入点（不改源码） | 含义 | 低基数标签 |
| :--- | :--- | :--- | :--- |
| `agent.chat.turn` | `ChatService.chatStream(..)` | 整轮对话端到端耗时；按返回 `Flux` 的 complete / error / cancel 生命周期停止，而非装配时刻 | `agentId`, `model` |
| `rag.search` | `KnowledgeBaseService.search(..)` | 混合检索（向量 + 关键词 RRF） | `mode`, `result.count` |
| `llm.embedding` | `QwenEmbeddingService.embedQuery(..)` / `embedBatch(..)` | 文本向量化 | `input.count`, `vector.count` |
| `rag.rerank` | `QwenRerankService.rerank(..)` | 神经精排 | `candidate.count`, `result.count` |
| `llm.client.build` | `DynamicChatModelFactory.createChatClient(..)` | 池化 ChatClient 构建/命中 | `providerId`, `providerType` |

**隐私与基数约束**：Span 上只记录方法名与低基数标签（模型/供应商/条数），**不记录**完整 prompt、查询原文、API Key 等敏感或高基数内容。

### 异步链路

- `ragIngestionExecutor`（文档入库）、`ragRetrievalExecutor`（召回）两个线程池由 `TracingContextConfig` 的 `BeanPostProcessor` 注入追踪装饰器：
  - 提交时快照 MDC map、当前父 `Observation` 与 `io.opentelemetry.context.Context`；
  - 池线程执行前还原 MDC、把快照的 OTel `Context` `makeCurrent()` 为当前上下文（打开 `Scope`），使池线程内新建的子 Span 继承相同 traceId 与父 spanId；
  - 任务结束后在 `finally` 中先清空观测持有者、再 `scope.close()`、最后还原池线程原有 MDC，防止不同请求的 MDC / 父 Span 在池化线程上残留。
- **Reactor 调度切换**：模型流经 `subscribeOn(boundedElastic())` 切换线程。`application.yml` 设置 `spring.reactor.context-propagation: auto`，启用 Reactor 自动上下文传播 Hook（`Hooks.enableAutomaticContextPropagation()`），使 OTel / MDC ThreadLocal 跨调度器传播；该开关独立于 OTLP 导出是否开启，导出关闭时 traceId 关联传播仍生效。

---

## 5. 在 Jaeger 中查看瀑布图并关联日志

1. 打开 <http://localhost:16686>，在 Search 中选择服务 `agent-platform`，查询最近 Trace。
2. 一条对话 Trace 下可看到分层瀑布：`agent.chat.turn` → `rag.search` → `llm.embedding` / `rag.rerank` → 外部模型 HTTP 调用，逐级展示耗时占比。
3. **日志关联**：后端日志格式为 `[%traceId%,%spanId%]`。
   - 桥接 Span 生效期间，MDC 的 `traceId` / `spanId` 写入的是 OTel 32-hex traceId / 16-hex spanId；
   - 日志中的 `traceId` 与 Jaeger Trace 列表中的 Trace ID 一一对应，可直接复制到 Jaeger 检索；
   - 响应头 `X-Trace-Id` 仍保持原有兼容契约（合法自定义头原样回显，否则生成 16-hex），与 OTel traceId 互不覆盖。
4. 工具审计表 `ai_tool_log.trace_id` 在 Span 作用域内记录的是当前链路 traceId，可与 Jaeger Trace 对齐回溯。

---

## 6. 上游 / 前端 Trace Context 接入（W3C）

- 后端桥接默认使用 **W3C Trace Context** 传播，自动接收上游网关/网关注入的 `traceparent: 00-<32hex-traceId>-<16hex-spanId>-01`（及 `tracestate`），并将其作为父 Span 继续向下传播。
- **前端后续接入（本次不改前端源码）**：前端发起请求时在请求头携带 W3C `traceparent` 即可把浏览器侧/网关侧链路与后端链路串联；当前后端已具备接收与接续能力，无需额外改动。
- 非法或缺失的 `traceparent` 不会产生有效远程 Span，后端按自身逻辑生成新的关联 ID。

---

## 7. 测试覆盖

新增测试全部为自包含单测（Mockito + 内存 `ObservationRegistry`），不连接 Collector / Jaeger / DB / Redis：

| 测试类 | 覆盖内容 |
| :--- | :--- |
| `TracingContextPropagationTest` | 线程池 MDC 快照传播、执行后 MDC 清理、装饰器仅作用于命名 RAG 线程池 |
| `AgentTracingAspectTest` | 切面拦截 `rag.search` / `llm.embedding` / `rag.rerank` / `llm.client.build` / `agent.chat.turn`；标签正确；异常记录 error 并重新抛出；`Flux` 契约与取消传播保持；AspectJ 代理真实 `KnowledgeBaseService` 生效 |
| `TracingW3cPropagationTest` | W3C `traceparent` 解析出匹配的 traceId/spanId；非法头得到无效上下文；过滤器 MDC 清理；默认配置 OTLP 导出关闭、采样默认值 |
| `AsyncOtelSpanPropagationTest` | 20 个并发 `CompletableFuture` 子 Span 共享父 traceId、`parentSpanId` 指回父 Span；池化线程复用时上一轮的 MDC / 观测持有者 / 活跃 Span 不泄漏到下一轮 |
| `ReactorContextPropagationTest` | yml 中 `spring.reactor.context-propagation=auto`；自动 Hook 开启后 MDC 跨 `subscribeOn(boundedElastic())` 传播 |

运行：

```bash
cd backend
mvn test
```
