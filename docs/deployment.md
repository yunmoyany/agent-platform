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
| `SQL_READONLY_DB_USERNAME` | 否 | `agent_readonly` | Text-to-SQL 专属只读账号；留空则 SQL 工具安全回退主数据源只读模式 |
| `SQL_READONLY_DB_PASSWORD` | 生产必填 | compose 内置开发默认值 | 专属只读账号密码；**生产必须覆盖**，勿使用脚本内开发默认密码 |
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

### 3.1 Text-to-SQL 只读账号授权

Text-to-SQL 工具装配独立只读连接池与专属 MySQL 账号 `agent_readonly`，仅对白名单 8 张分析/演示表授予 `SELECT`，完整方案见 [**readonly-sql.md**](./readonly-sql.md)。

**新环境（MySQL 数据卷为空，容器首启）**：`docker-compose.yml` 已将 [`ops/mysql/init/`](../ops/mysql/init) 挂载到 `/docker-entrypoint-initdb.d/`，首启自动执行 `01-readonly-user.sql` 建号授权，无需额外操作。

**已有数据卷（init 脚本不会重复执行，必做手动授权）**：

```bash
# 1. 编辑 ops/mysql/provision-readonly-user.sql，把 <REPLACE_WITH_READONLY_PASSWORD> 替换为强密码
#    （数据库名非 agent_platform 时，同步替换 GRANT 语句中的 schema 名）

# 2. 用具备 GRANT 权限的账号执行
mysql -h <mysql-host> -P 3306 -u root -p agent_platform \
    < ops/mysql/provision-readonly-user.sql

# 3. backend 环境变量保持同一账号密码
#    SQL_READONLY_DB_USERNAME=agent_readonly
#    SQL_READONLY_DB_PASSWORD=<与脚本中同一密码>
```

验证授权（应仅列出 8 张白名单表的 `SELECT`，不应出现 `agent_platform.*`、`sys_user`、`ai_model_provider` 或任何写权限）：

```sql
SHOW GRANTS FOR 'agent_readonly'@'%';
```

**回退与关闭**：若未配置 `SQL_READONLY_DB_USERNAME`（或 `SQL_TOOL_ENABLED=false`），SQL 工具直接复用主数据源、在自身只读事务模板中执行，不额外建池；专用池建连失败不影响应用启动（懒建连 + 超时控制）。回退到主数据源模式不影响其它业务事务。

---

## 4. 本地开发与测试

### 4.1 仅启动基础中间件（MySQL + Redis + Qdrant）

```bash
docker compose up -d mysql redis qdrant
```

### 4.2 后端运行与测试（Java 21）

```bash
cd backend

# 运行全部 JUnit 5 单测 + MockMvc 集成/回归测试（当前 main 共 86 个 @Test 用例）
mvn test

# 启动 Spring Boot（默认监听 :8083）
mvn spring-boot:run
```

### 4.3 前端运行与测试（Vue 3 + Vite）

```bash
cd frontend
npm ci

# 运行前端 Node 原生单测（redirect / SSE 解析 / Markdown / 评测导出）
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

---

## 7. 生产环境安全建议

- **修改初始管理员密码**：内置演示账号 `admin` / `admin123` 仅供开箱体验，首次登录后应立即修改为强密码；如对外暴露，建议另行关闭演示账号。
- **覆盖只读账号默认密码**：`SQL_READONLY_DB_PASSWORD` 必须在 `.env` 中设置为强密码，并与库内 `agent_readonly` 账号密码保持一致；切勿使用 init 脚本内的开发默认密码 `AgentReadOnly#2026!`。
- **核对最小授权**：部署后执行 `SHOW GRANTS FOR 'agent_readonly'@'%';`，确认仅 8 张白名单表 `SELECT`，无全库通配授权、无 `sys_user` / `ai_model_provider` 访问权限、无写/DDL/DCL 权限。
- **其余密钥生产覆盖**：`JWT_SECRET`（≥64 字符随机串）、`CRYPTO_SECRET`（32 字节 AES 密钥）、`MYSQL_ROOT_PASSWORD` / `MYSQL_PASSWORD`、`REDIS_PASSWORD` 均不得保留 compose 内置开发默认值；模型 API Key 经 AES-256-GCM 加密落库，加密主密钥需独立保管。

### 7.1 生产启动方式（prod override）

生产环境不要直接 `docker compose up`，而是叠加 `docker-compose.prod.yml` override 文件启动；该文件会强制激活 `prod` profile、开启强密钥启动校验（`SecuritySecretStrengthChecker`），并要求下列凭据必须在 `.env` 中显式提供，未设置时 Compose 直接报错，不回退到内置开发弱默认值：

```bash
# 先在 .env 中填好 JWT_SECRET / CRYPTO_SECRET / MYSQL_ROOT_PASSWORD / MYSQL_PASSWORD /
# REDIS_PASSWORD / SQL_READONLY_DB_PASSWORD（强随机值）
docker compose -f docker-compose.yml -f docker-compose.prod.yml up -d --build
```

- `SPRING_PROFILES_ACTIVE=prod` 与 `ENFORCE_STRONG_SECRETS=true`：启动期校验 JWT/AES 密钥不得为源码内置默认值且长度达标，数据库主账号、Redis、只读账号密码不得为 `AgentDb#2026!` / `AgentRedis#2026!` / `AgentReadOnly#2026!` 等内置弱默认值，命中即拒绝启动。
- override 同时默认关闭演示管理员账号（`DEMO_ADMIN_ENABLED=false`）；本地开发、CI 与开箱体验仍使用基础 `docker-compose.yml`，保持默认密钥可直接启动。
