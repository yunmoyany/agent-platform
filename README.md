# Agent Platform · AI 智能体平台

基于 **Java 21 + Spring Boot 3.5 + Spring AI 1.1 + Vue 3.5 + Python 本地 Embedding 微服务** 构建的全链路 AI 智能体平台，集成 **ReAct Function Calling 工具调用、RAG 本地知识库检索、SSE 流式对话与 MySQL 多会话持久化记忆**。

---

## 系统架构

```mermaid
flowchart LR
    FE["Vue 3.5 + Element Plus<br/>SSE 打字机对话 / 知识库管理"] -->|"HTTP / SSE (/api/*)"| BE["Spring Boot 3.5 + Spring AI 1.1<br/>ChatController / ChatService"]
    BE -->|"OpenAI 兼容协议 (/paas/v4/chat/completions)"| LLM["智谱 GLM-4 (glm-4-flash)"]
    BE -->|"ReAct @Tool 循环"| TOOLS["AgentTools (时间/计算/城市/天气)<br/>+ KnowledgeTools (RAG 检索)"]
    BE -->|"最近 20 条上下文持久化"| DB[("MySQL 8<br/>ai_session / ai_message / city")]
    BE -->|"HTTP /embed (支持 chunked)"| EMB["Python Embedding 微服务<br/>fastembed + bge-small-zh-v1.5"]
    BE --> VS[("SimpleVectorStore<br/>本地向量索引")]
```

---

## 核心工程亮点

- **Function Calling（ReAct 工具调用循环）**：基于 Spring AI `@Tool` 注册时间、计算器、城市数据库、天气 4 个业务工具，并将知识库检索封装为 `KnowledgeTools` 工具，由大模型自主决策调用、框架执行并回填结果生成回答。
- **RAG 文档切分与本地向量化服务**：支持 TXT / Markdown 文档上传入库，按段落聚合并对长段落执行 **300 字滑窗（50 字重叠）** 切分；独立基于 Python `fastembed` + `bge-small-zh-v1.5` 搭建轻量级本地 Embedding 微服务，向量化后存入 `SimpleVectorStore` 并检索 Top-3 片段。
- **SSE 流式对话与多会话记忆**：后端通过 SSE 逐块推送回答，Vue 3 前端打字机式增量拼接；基于 `ai_session` / `ai_message` 双表持久化会话，按最近 20 条历史构造上下文，在连贯性与 Token 成本之间取得平衡。
- **跨语言协议适配与传输层排错**：
  - 自定义 `OpenAiApi` `completionsPath` 解决 Spring AI OpenAI 客户端默认拼接 `/v1/chat/completions` 与智谱 `/v4` 端点不兼容导致的 404；
  - 排查并修复 Python 向量服务在跨 TCP 分包场景下单次 `read()` 截断以及 Java `RestClient` 发送 `Transfer-Encoding: chunked` 请求体的读取兼容问题（循环读满 + `chunked` 解码 + `ThreadingHTTPServer` 并发防阻塞）。

---

## 技术栈

| 模块 | 技术选型 |
|---|---|
| **后端服务（`backend/`）** | Java 21、Spring Boot 3.5.16、Spring AI 1.1.8、MyBatis-Plus 3.5.17、MySQL 8 |
| **向量化微服务（`embedding-service/`）** | Python 3、`fastembed`、`BAAI/bge-small-zh-v1.5`、`ThreadingHTTPServer` |
| **前端工作台（`frontend/`）** | Vue 3.5、Vite 6、Element Plus 2.9、Pinia、Vue Router 4、Axios |

---

## 目录结构

```text
agent-platform/
├── backend/                  # Spring Boot + Spring AI 后端服务（端口 8083）
│   ├── data/kb-demo/         # 示例知识库文档
│   └── src/main/resources/sql/init.sql  # MySQL 建表与示例数据脚本
├── embedding-service/        # Python 本地 Embedding 微服务（端口 8601）
└── frontend/                 # Vue 3 + Vite 前端（端口 5175，代理 /api -> 8083）
```

---

## 快速启动

### 1. 初始化数据库
在 MySQL 8 中导入 `backend/src/main/resources/sql/init.sql` 创建 `agent_platform` 数据库与基础表。

### 2. 启动 Python 本地 Embedding 微服务
```bash
cd embedding-service
# Windows 可直接双击或运行 run-embed.bat
python -m venv .venv
.venv/Scripts/pip install -r requirements.txt
.venv/Scripts/python server.py
```

### 3. 启动 Spring Boot 后端
配置环境变量后启动（智谱 API Key 通过环境变量注入，无硬编码密钥）：
```bash
cd backend
# Windows CMD 示例
set GLM_API_KEY=your_zhipu_api_key
set DB_USERNAME=root
set DB_PASSWORD=your_mysql_password
mvn spring-boot:run
```

### 4. 启动 Vue 3 前端
```bash
cd frontend
npm install
npm run dev
```
浏览器访问 `http://localhost:5175` 即可体验。

---

## License

[MIT](./LICENSE)
