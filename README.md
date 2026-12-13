# Agent Platform v2.3 · 全栈可观测 AI 智能体平台

[![CI](https://github.com/yunmoyany/agent-platform/actions/workflows/ci.yml/badge.svg)](https://github.com/yunmoyany/agent-platform/actions/workflows/ci.yml)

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

1. **全链路可观测 ReAct 编排 + Human-in-the-Loop (HITL) 高危审批**
   - 自研 `ObservableToolCallback` 统一拦截内置工具、RAG 工具与 MCP 外部工具执行，实时推送 `meta / tool_start / approval_required / approval_resolved / tool_end / citation / token / done / error` 结构化 SSE 事件。
   - **真实 HITL 挂起与放行机制**：对高危工具（如受控 Text-to-SQL `executeReadOnlySql`、外部 MCP 工具，支持按 Agent 自定义审批清单），工具线程通过 `CompletableFuture` 挂起等待，前端对话气泡实时渲染「同意执行 / 拒绝执行」确认卡片，审批结果落库 `ai_approval_request` 并即时唤醒 ReAct 循环。
   - 每次工具调用自动落库 `ai_tool_log`（入参、返回、状态、耗时、TraceId），前端提供可观测审计大盘与 KPI 统计。
2. **实用工具集 + 受控只读 Text-to-SQL + 内置标准 MCP Server**
   - 内置 **实时联网搜索（Bing CN Top-5）**、**受控只读 Text-to-SQL**（`SafeSqlValidator` 白名单表校验 + 阻断一切 DDL/DML/敏感表/注释/时间盲注 + 强制 `LIMIT 50`）、**安全数学解析器**（自研递归下降 `SafeMathEvaluator` 替代 `SpelExpressionParser`，彻底消除 SpEL RCE 漏洞）。
   - 同时支持外部 MCP（SSE / Streamable HTTP）工具发现，并内置开箱即用的标准 MCP Streamable HTTP 运维服务端（`/api/mcp-builtin/rpc`）。
3. **异步多格式 Hybrid RAG + 量化评测台（RAG Eval）**
   - 支持 `.txt / .md / .pdf / .docx` 上传，独立 `@Async` 线程池异步执行「解析 → 结构化滑窗切分 → 千问 `text-embedding-v4`（1024 维，自动 <=10 微批）→ Qdrant HNSW 入库」。
   - 内置 **RAG 评测台**（`EvalView`）：支持选择目标知识库一键生成 **24 题 Java/Spring/MySQL/Redis/JVM/RAG 基准集**、导出**纯参考答案语料（不含题干防泄露）**，并在评测时**奇偶交替先跑 Vector / Hybrid** 消除 Redis 查询缓存导致的耗时偏置。
   - 清空 Redis 向量缓存后，在 24 个独立切片语料库上实测 **Top-5（threshold=0.25）公平对比结果**（加入中英文停用词过滤与技术词优先提取后，词法 Recall@5 从 `79.2% → 83.3%`、MRR 从 `0.6979 → 0.7500`，Hybrid MRR 从 `0.9167 → 0.9306`）：

| 检索策略 | Top-5 召回率 (Recall@5) | 平均倒数排名 (MRR@5) | 平均耗时（交替冷启动公平实测） |
| :--- | :---: | :---: | :---: |
| Pure Vector (Qdrant + 千问 v4 1024d) | 100.0% | 1.0000 | 82 ms |
| Lexical Keyword (MySQL + 停用词过滤) | 83.3% | 0.7500 | 7 ms |
| Hybrid RRF (Vector 0.7 + Keyword 0.3) | 100.0% | 0.9306 | 79 ms |

   > 评测解读：在语义改写题上，纯词法检索漏召 4/24 题（Recall 83.3%），而千问 v4 向量与 RRF 混合检索均保持 100% 召回；通过停用词过滤抑制宽泛 bigram 噪声后，词法与混合 MRR 均获得可观测提升。

4. **生产级多租户安全与完整工作流闭环**
   - Spring Security + JWT 无状态认证与多用户严格数据隔离（新用户注册自动初始化个人知识库、内置 Agent 自动限定在当前用户知识库范围）、模型供应商一键连通性测试（`POST /api/providers/{id}/test`）、失败文档一键重试、会话重命名、HITL 审批审计视图与 `message_id` 精确回填。
   - API Key AES-256-GCM 加密存储、Redis 滑动窗口限流、Flyway（V1/V2/V3）迁移、GitHub Actions CI 以及 **17 项后端 JUnit 5（含 HITL 并发挂起/放行/拒绝测试）+ 3 项前端 Node 单测**。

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
