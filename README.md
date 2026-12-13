# Agent Platform v2.7 · 全栈可观测 AI 智能体平台

[![CI](https://github.com/yunmoyany/agent-platform/actions/workflows/ci.yml/badge.svg)](https://github.com/yunmoyany/agent-platform/actions/workflows/ci.yml)

基于 **Java 21 + Spring Boot 3.5 + Spring AI 1.1 + MySQL 8.0 + Redis 7 + Qdrant + 千问向量模型 (`text-embedding-v4`) + Vue 3.5** 构建的生产级 AI 智能体工作台，支持 **多模型路由、可配置 Agent、ReAct 工具调用、MCP 协议扩展、异步多格式混合 RAG、结构化 SSE 可观测审计与 JWT 多用户隔离**。

---

## 系统架构

```mermaid
flowchart TB
    FE["Vue 3.5 + Pinia + Element Plus<br/>Nginx :8080 (SSE 无缓冲代理)"] -->|"REST + Typed SSE (/api/*)"| BE["Spring Boot 3.5 + Spring AI 1.1 (:8083)<br/>JWT Auth / Redis 限流 / TraceId MDC / Agent 编排"]
    BE -->|"多模型动态路由 (OpenAI 兼容)"| LLM["任意 OpenAI 兼容 API（DeepSeek / 通义千问 / OpenAI / 硅基流动 / 智谱 / Ollama / OneAPI）"]
    BE -->|"OpenAI 兼容 Embeddings (1024d)"| EMB["阿里云百炼 · 千问 text-embedding-v4"]
    BE -->|"SSE / Streamable HTTP"| MCP["外部 MCP Tool Servers"]
    BE --> MySQL[("MySQL 8.0 (Flyway)<br/>用户 / Agent / 会话 / 审计日志 / 切片文本")]
    BE --> Redis[("Redis 7<br/>热会话缓存 / 限流 / JWT 吊销 / 查询向量缓存")]
    BE --> Qdrant[("Qdrant 向量库<br/>1024 维 HNSW 余弦索引 + 多租户 Payload 过滤")]
```

---

## 核心工程亮点

1. **全链路可观测 ReAct 编排 + Human-in-the-Loop (HITL) 高危审批**
   - 自研 `ObservableToolCallback` 统一拦截内置工具、RAG 工具与 MCP 外部工具执行，实时推送 `meta / tool_start / approval_required / approval_resolved / tool_end / citation / token / done / error` 结构化 SSE 事件。
   - **真实 HITL 挂起与放行机制**：对高危工具（如受控 Text-to-SQL `executeReadOnlySql`、外部 MCP 工具，支持按 Agent 自定义审批清单），工具线程通过 `CompletableFuture` 挂起等待，前端对话气泡实时渲染「同意执行 / 拒绝执行」确认卡片，审批结果落库 `ai_approval_request` 并即时唤醒 ReAct 循环。
   - 每次工具调用自动落库 `ai_tool_log`（入参、返回、状态、耗时、TraceId），前端提供可观测审计大盘与 KPI 统计。
2. **实用工具集 + 受控只读 Text-to-SQL + 内置标准 MCP Server**
   - 内置 **实时联网搜索（Bing CN Top-5）**、**受控只读 Text-to-SQL**（`SafeSqlValidator` 白名单表校验 + 阻断一切 DDL/DML/敏感表/注释/时间盲注 + 强制 `LIMIT 50`）、**安全数学解析器**（自研递归下降 `SafeMathEvaluator` 替代 `SpelExpressionParser`，彻底消除 SpEL RCE 漏洞）。
   - 同时支持外部 MCP（SSE / Streamable HTTP）工具发现，并内置开箱即用的标准 MCP Streamable HTTP 运维服务端（`/api/mcp-builtin/rpc`）。
3. **两阶段异步多格式 Hybrid RAG（千问 v4 + Qdrant + `gte-rerank-v2` 精排）+ 量化评测台**
   - 支持 `.txt / .md / .pdf / .docx` 上传，独立 `@Async` 线程池异步执行「解析 → 结构化滑窗切分 → 千问 `text-embedding-v4`（1024 维，自动 <=10 微批）→ Qdrant HNSW 入库」。
   - **两阶段生产级检索**：Stage-1（Qdrant HNSW 向量 + MySQL 停用词过滤词法 → RRF 粗排 Top-10）→ Stage-2（阿里云百炼 **`gte-rerank-v2` 交叉编码器精排** → Top-K，支持自动降级回 RRF）。
   - 内置 **RAG 评测台**（`EvalView`）：支持选择目标知识库一键生成 **24 题基准集**、导出**纯参考答案语料（不含题干防泄露）**，并**奇偶交替先跑 Vector / Hybrid** 消除 Redis 查询缓存偏置。清空缓存后 24 切片公平实测演进对比（Top-5，threshold=0.25）：

| 检索策略（迭代演进） | Recall@5 | MRR@5 | 平均耗时（公平交替实测） |
| :--- | :---: | :---: | :---: |
| Lexical Keyword (MySQL + 停用词过滤) | 83.3% | 0.7500 | 7 ms |
| Pure Vector (Qdrant + 千问 `text-embedding-v4` 1024d) | 100.0% | 1.0000 | 84 ms |
| Stage-1 Hybrid RRF (v2.2 原始 → v2.3 停用词调优) | 100.0% | 0.9167 → 0.9306 | 79 ms |
| **Two-Stage Hybrid RRF + `gte-rerank-v2` 精排 (v2.4)** | **100.0%** | **0.9792 (+0.0625)** | **168 ms** |

4. **Linear Light 浅白极简工作台、自由多模型接入与全栈可观测 (v2.7)**
   - **Linear Light 浅白极简设计系统**：采用柔和浅灰外框（`#F4F5F7`）+ 纯白悬浮圆角内嵌画布（`#FFFFFF`）+ `1px` 极细边框 + 克制极简石墨黑主色（`#18181B`），**彻底消除暗黑压抑感、廉价亮紫/默认蓝及双侧边栏割裂感**——将导航与「最近对话」融合为统一单侧边栏，并内置全局 **`Ctrl+K` / `⌘K` 命令面板**。
   - **完全自由的自定义 API 模型管理**：彻底移除固定模型绑定，支持接入**任意 OpenAI 兼容协议接口**（DeepSeek / 阿里云百炼 / OpenAI / 硅基流动 / 智谱 / 本地 Ollama / OneAPI / NewAPI 等），支持**一键拉取远端 `/models` 模型列表**、多模型标签自由增删与设为默认、单模型连通性检测，Agent 与聊天框动态联动所配模型。
   - **OpenAPI 3 & Prometheus**：内置 Swagger UI（`/swagger-ui/index.html`，支持 Bearer JWT 调试）与 Actuator Prometheus 指标端点（`/actuator/prometheus`，暴露 `agent_rag_search_duration_seconds`、`agent_tool_calls_total` 自定义指标）。
   - **多租户与完整工作流**：Spring Security + JWT（新用户自动建库、内置 Agent 严格按 `user_id` 隔离）、会话重命名、对话 Markdown 导出、一键重新生成、聊天内模型热切换、失败文档一键重试、HITL 审批审计视图与 `message_id` 回填。
   - **前端性能优化与 CI**：按需注册 `highlight.js/lib/core` 将 `ChatView.js` 打包体积压缩 **79.5%**（`1,133 kB → 232 kB`）；配套 GitHub Actions CI、Flyway（V1–V3）迁移与 **17 项后端 JUnit 5（含 HITL 并发竞态测试）+ 3 项前端 Node 单测**。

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

> 如需体验对话，进入左侧「模型与 MCP」点击「自定义 API 模型」或快捷预设，填写任意 OpenAI 兼容 Base URL 与 API Key（支持一键拉取 `/models` 列表）即可生效。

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
