# 部署与本地开发指南（Deployment & Development）

本文档说明如何通过 Docker Compose 一键部署 Agent Platform，或进行前后端本地开发与测试。

---

## 1. 环境准备

- **Docker 部署**：Docker 24+ & Docker Compose v2+
- **本地开发**：JDK 21、Maven 3.9+、Node.js 22+
- **外部 API Key**：
  - **向量与精排（推荐）**：阿里云百炼 DashScope API Key（用于 `text-embedding-v4` 与 `gte-rerank-v2`）
  - **对话模型（自由配置）**：任意 OpenAI 兼容接口（DeepSeek / 通义千问 / 智谱 GLM / OpenAI / 硅基流动 / 本地 Ollama / OneAPI 等），可在启动后通过 Web 页面「模型与 MCP」动态添加，支持一键拉取 `/models`。

---

## 2. 环境变量说明

复制 `.env.example` 为 `.env` 后按需修改：

| 变量名 | 必填 | 默认值 | 说明 |
| :--- | :---: | :--- | :--- |
| `WEB_PORT` | 否 | `8080` | 前端 Nginx 对外暴露端口 |
| `MYSQL_DATABASE` / `MYSQL_USER` / `MYSQL_PASSWORD` | 否 | `agent_platform` / `agent` | MySQL 8.0 连接凭证 |
| `REDIS_PASSWORD` | 否 | 见 compose | Redis 7 认证密码 |
| `JWT_SECRET` | 生产必填 | 内置开发值 | HS256 JWT 签名密钥（建议 ≥ 64 字符） |
| `CRYPTO_SECRET` | 生产必填 | 内置开发值 | 模型 API Key 静态加密主密钥（AES-256-GCM） |
| `EMBEDDING_API_KEY` | 启用 RAG 时必填 | 空 | 阿里云百炼 DashScope API Key（同时复用为默认 Rerank Key） |
| `EMBEDDING_MODEL` / `EMBEDDING_DIMENSIONS` | 否 | `text-embedding-v4` / `1024` | 向量模型与维度 |
| `DEEPSEEK_API_KEY` / `GLM_API_KEY` / `DASHSCOPE_CHAT_API_KEY` / `OPENAI_API_KEY` | 否 | 空 | 可选：启动时自动初始化的默认对话供应商 |

---

## 3. Docker Compose 一键部署

### 方式 A：源码多阶段构建（推荐）

```bash
cp .env.example .env
# 编辑 .env，填入 EMBEDDING_API_KEY 及安全密钥

docker compose up -d --build
docker compose ps
```

### 方式 B：本地预编译产物快速打包

在服务器内存受限（如 2C4G）时，可先在本地完成 Maven 与 Vite 构建，再使用预编译 compose 覆盖配置启动：

```bash
cd backend && mvn clean package -DskipTests -B && cd ..
cd frontend && npm ci && npm run build && cd ..
docker compose -f docker-compose.yml -f docker-compose.prebuilt.yml up -d --build
```

---

## 4. 本地开发与测试

### 4.1 仅启动基础中间件（MySQL + Redis + Qdrant）

```bash
docker compose up -d mysql redis qdrant
```

### 4.2 后端运行与测试（Java 21）

```bash
cd backend

# 运行全部 JUnit 5 单元测试
mvn test

# 启动 Spring Boot（默认监听 :8083）
mvn spring-boot:run
```

### 4.3 前端运行与测试（Vue 3 + Vite）

```bash
cd frontend
npm ci

# 运行前端单元测试
npm test

# 启动开发服务器（http://localhost:5175，自动代理 /api -> :8083）
npm run dev

# 生产构建
npm run build
```

---

## 5. 服务访问与健康检查端点

| 入口 | 地址 | 说明 |
| :--- | :--- | :--- |
| **Web 工作台** | `http://localhost:8080` | 默认演示账号：`admin` / `admin123` |
| **聚合健康检查** | `http://localhost:8083/api/health` | 返回 MySQL / Redis / Qdrant / Embedding / Rerank 实时状态 |
| **Swagger UI (OpenAPI 3)** | `http://localhost:8083/swagger-ui/index.html` | 支持 Bearer JWT 认证调试全部 REST 接口 |
| **Prometheus 指标** | `http://localhost:8083/actuator/prometheus` | 暴露 JVM 指标及自定义业务指标（RAG 检索耗时、工具调用计数） |
| **内置 MCP Server** | `http://localhost:8083/api/mcp-builtin/rpc` | 标准 Streamable HTTP JSON-RPC 2.0 运维工具端点（仅允许本机回环调用） |

---

## 6. 监控与告警接入（Prometheus + Grafana）

仓库 `ops/` 目录内置开箱即用的生产可观测配置：
- [`ops/prometheus.yml`](../ops/prometheus.yml)：采集 `backend:8083/actuator/prometheus` 全部业务与 JVM 指标
- [`ops/alert-rules.yml`](../ops/alert-rules.yml)：内置 4 条 SLO 告警规则（`QwenRerankCircuitBreakerOpen`、`HighRagSearchLatency`、`HighAgentToolErrorRate`、`HighJvmHeapUsage`）
- [`ops/grafana-dashboard.json`](../ops/grafana-dashboard.json)：直接导入 Grafana 即可展示 Rerank 熔断状态、工具调用成功率、Embedding L1/L2/Single-Flight 缓存命中拆解、分模式 RAG 延迟与 JVM 堆内存曲线
