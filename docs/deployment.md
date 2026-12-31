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
| `MYSQL_DATABASE` / `MYSQL_USER` / `MYSQL_PASSWORD` | 否 | `agent_platform` / `agent` | MySQL 8.0 业务库连接凭证 |
| `MYSQL_ROOT_PASSWORD` | 生产必填 | 内置开发值 | MySQL root 密码；prod override 强制非空，且不得为内置弱默认值 |
| `SQL_READONLY_DB_USERNAME` | 否 | `agent_readonly` | Text-to-SQL 专属只读账号；留空则 SQL 工具安全回退主数据源只读模式 |
| `SQL_READONLY_DB_PASSWORD` | 生产必填 | compose 内置开发默认值 | 专属只读账号密码；**生产必须覆盖**，勿使用脚本内开发默认密码 |
| `SQL_TOOL_ENABLED` | 否 | `true` | Text-to-SQL 工具开关；关闭后不建专用只读池 |
| `SQL_TOOL_QUERY_TIMEOUT_SECONDS` | 否 | `5` | 只读查询超时（秒）；其余 `SQL_TOOL_ALLOWED_TABLES` / `SQL_TOOL_MASKED_COLUMNS` / `SQL_TOOL_SLOW_QUERY_MS` 见 `.env.example` |
| `REDIS_PASSWORD` | 生产必填 | 见 compose | Redis 7 认证密码；prod override 强制非空，且不得为内置弱默认值 |
| `JWT_SECRET` | 生产必填 | 内置开发值 | HS256 JWT 签名密钥（建议 ≥ 64 字符；启动强校验要求 ≥ 32 字节）；轮换后既有登录态失效 |
| `CRYPTO_SECRET` | 生产必填 | 内置开发值 | 模型 API Key 与 MCP 请求头静态加密主密钥（AES-256-GCM）；启动强校验要求 ≥ 32 字节；**轮换前必须先重加密存量 `enc::` 密文，见 [ops-runbook §4.1](./ops-runbook.md#41-生产加固状态与密钥轮换)** |
| `JWT_BLACKLIST_FAIL_OPEN` | 否 | `true` | Redis 故障时 JWT 黑名单是否放行（true=fail-open，false=fail-closed） |
| `ENFORCE_STRONG_SECRETS` | 否 | `false` | 启动期强密钥校验；prod override 强制为 `true`（`prod` profile 下即便未显式设置也会自动开启） |
| `DEMO_ADMIN_ENABLED` | 否 | `true` | 是否播种演示管理员账号；prod override 默认 `false` |
| `ADMIN_INITIAL_PASSWORD` | 生产首次建库时必填 | 空 | 初始管理员密码；留空回退演示密码 `admin123`（仅 dev/test）；prod profile 下需 ≥ 12 位且非常见弱口令，否则 fail-fast |
| `CORS_ALLOWED_ORIGINS` | 否 | 本机回环 + `5175` | 逗号分隔 CORS 允许来源，禁止 `*` 通配 |
| `TRUSTED_PROXIES` | 否 | 本机回环 + 私网段 | 逗号分隔可信代理 IP/CIDR；仅在其后才采信 `X-Forwarded-For` |
| `EMBEDDING_BASE_URL` | 否 | 百炼兼容端点 | 向量模型 OpenAI 兼容端点 |
| `EMBEDDING_API_KEY` | 启用 RAG 时必填 | 空 | 阿里云百炼 DashScope API Key（同时复用为默认 Rerank Key） |
| `EMBEDDING_MODEL` / `EMBEDDING_DIMENSIONS` | 否 | `text-embedding-v4` / `1024` | 向量模型与维度 |
| `RERANK_API_KEY` | 否 | 空 | Rerank 精排 Key；留空复用 `EMBEDDING_API_KEY`（同一百炼账号） |
| `RERANK_MODEL` / `RERANK_ENABLED` | 否 | `gte-rerank-v2` / `true` | 精排模型与精排开关 |
| `DEEPSEEK_API_KEY` / `GLM_API_KEY` / `DASHSCOPE_CHAT_API_KEY` / `OPENAI_API_KEY` | 否 | 空 | 可选：启动时自动初始化的默认对话供应商 |
| `APP_SANDBOX_*` | 否 | 见 `.env.example` 注释 | Docker 代码沙箱开关 / 镜像 / 限额，仅叠加 `docker-compose.sandbox.yml` 时生效；见 [code-sandbox.md §7](./code-sandbox.md) |

> 完整键名、默认值与注释以 `.env.example` 为准；上表仅列部署时常用项。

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

### 3.1 Compose 覆盖文件组合

仓库根目录的 compose 文件均以 `docker-compose.yml` 为基础叠加使用，override 文件不能单独启动；按需叠加，可多选（基础文件始终排在最前）：

| Compose 文件 | 用途 | 叠加命令示例 |
| :--- | :--- | :--- |
| `docker-compose.yml` | 基础编排（MySQL / Redis / Qdrant / backend / frontend），默认开发密钥可直接启动 | `docker compose up -d --build` |
| `docker-compose.prebuilt.yml` | 预编译产物构建（切换 `Dockerfile.prebuilt`），适合内存受限服务器本地构建后打包 | `docker compose -f docker-compose.yml -f docker-compose.prebuilt.yml up -d --build` |
| `docker-compose.tracing.yml` | 追加 OTel Collector + Jaeger，开启后端 OTLP 链路导出（详见 [tracing.md](./tracing.md)） | `docker compose -f docker-compose.yml -f docker-compose.tracing.yml up -d --build` |
| `docker-compose.prod.yml` | 生产强密钥校验、`prod` profile、关闭演示账号（见 §7.1） | `docker compose -f docker-compose.yml -f docker-compose.prod.yml up -d --build` |
| `docker-compose.sandbox.yml` | 可选 Docker 代码沙箱（默认关闭；挂载宿主 Docker socket 有 root 等价风险，详见 [code-sandbox.md §7](./code-sandbox.md)） | `docker compose -f docker-compose.yml -f docker-compose.sandbox.yml up -d` |

> 叠加多个 override 时依次追加 `-f`，例如生产 + 追踪：`docker compose -f docker-compose.yml -f docker-compose.tracing.yml -f docker-compose.prod.yml up -d --build`。

**腾讯云 2C4G 生产实例（2026-12-31 加固后）实际使用 4 文件叠加**：`docker-compose.yml` + `docker-compose.prebuilt.yml` + `docker-compose.sandbox.yml` + `docker-compose.prod.yml`（部署目录 `/home/ubuntu/agent-platform`）。因后续重建必须继续带上 `docker-compose.prod.yml`，否则会退回开发弱默认配置：

```bash
# 生产启动 / 重建（容器镜像已就绪时不重新构建）
docker compose -f docker-compose.yml -f docker-compose.prebuilt.yml \
    -f docker-compose.sandbox.yml -f docker-compose.prod.yml up -d --no-build

# 前端更新 dist 后：Dockerfile.prebuilt 在构建时 COPY dist 进镜像（非目录挂载），必须重建前端镜像
docker compose -f docker-compose.yml -f docker-compose.prebuilt.yml \
    -f docker-compose.sandbox.yml -f docker-compose.prod.yml up -d --build --no-deps frontend

# 后端更新 jar 后同理重建 backend 镜像
docker compose -f docker-compose.yml -f docker-compose.prebuilt.yml \
    -f docker-compose.sandbox.yml -f docker-compose.prod.yml up -d --build --no-deps backend
```

> 后续如叠加其它 override（如 `docker-compose.tracing.yml`），在上述 4 个 `-f` 基础上继续追加即可；`docker-compose.prod.yml` 不可省略。

### 3.2 Text-to-SQL 只读账号授权

Text-to-SQL 工具装配独立只读连接池与专属 MySQL 账号 `agent_readonly`，仅对白名单 8 张分析/演示表授予 `SELECT`，完整方案见 [**readonly-sql.md**](./readonly-sql.md)。

**新环境（MySQL 数据卷为空，容器首启）**：`docker-compose.yml` 已将 [`ops/mysql/init/`](../ops/mysql/init) 挂载到 `/docker-entrypoint-initdb.d/`。initdb 早于后端 Flyway 建表执行，`01-readonly-user.sql` 先创建 `agent_readonly` 账号并定义授权补齐存储过程（过程内逐表判断 `information_schema` 中表已存在才授权，缺表跳过，避免首启 ERROR 1146）；后端启动、Flyway 建表完成后由 `ReadonlyGrantInitializer` 回调该过程补齐 8 张白名单表的 `SELECT`，无需额外操作。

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

# 运行全部 JUnit 5 单测 + MockMvc 集成/回归测试（当前 main 全量 804 个 @Test，本地离线全量基线）
mvn -o -B test

# 仅跑启动装配冒烟回归（无需 MySQL / Redis / Qdrant）
mvn -o -B test -Dtest=StartupWiringSmokeTest

# 启动 Spring Boot（默认监听 :8083）
mvn spring-boot:run
```

**启动装配回归防范**：`backend/src/test/java/com/agent/platform/bootsmoke/StartupWiringSmokeTest.java` 用真实 `@SpringBootTest` 启动 `AgentPlatformApplication`：主库为内嵌 H2（`MODE=MySQL`，关闭 Flyway 并以 `bootsmoke/schema-h2.sql` 建启动相关表），只读库为独立 H2 连接池，Redis 仅用 `@MockitoBean RedisMessageListenerContainer` 屏蔽同步连网监听。用于拦截 Bean 循环依赖、自定义 `sqlToolDataSource` 导致 Boot 主 `DataSourceAutoConfiguration` 退让、`@Qualifier` 缺失及 `@Value`/`@ConfigurationProperties` 绑定失败等「启动即崩溃」缺陷（对应线上曾发生的 `BeanCurrentlyInCreationException`）。`backend/pom.xml` 为此新增 test scope 依赖 `com.h2database:h2:2.2.224`。

### 4.3 前端运行与测试（Vue 3 + Vite）

```bash
cd frontend
npm ci

# 运行前端 Node 原生单测（redirect / SSE 解析 / Markdown / 评测导出）
npm test

# 启动开发服务器（http://localhost:5175，自动代理 /api -> :8083）
npm run dev

# 生产构建（Vite 手动分包，Element Plus 按依赖层拆分，无 >500KB 告警）
npm run build
```

`frontend/src/utils/manualChunks.js` 按 Element Plus 组件依赖 DAG 分层，将组件拆为 `element-plus-components-0..6`、共享基础模块归入 `element-plus-core`、图标归入 `element-plus-icons`（另有 `element-plus-extra` 兜底与 `element-plus-deps` 叶子依赖），避免单个超大 chunk 与 chunk 间循环依赖；当前本地基线 `npm test` 96/96、`npm run test:unit` 129/129、`npm run build` exit 0。

---

## 5. 服务访问与健康检查端点

| 入口 | 地址 | 说明 |
| :--- | :--- | :--- |
| **Web 工作台** | `http://localhost:8080` | 开发环境默认演示账号：`admin` / `admin123`；生产环境 `admin123` 已失效，凭据见服务器 `~/agent-platform/ADMIN_CREDENTIALS.txt`（chmod 600） |
| **公网 Web 工作台（tx2c4g 加固后）** | `http://124.220.175.242:8080` | 生产 4 文件叠加启动，仅用服务器私有管理员凭据登录；后端健康端点仅服务器本机 `127.0.0.1:8083/api/health` 可达 |
| **聚合健康检查** | `http://localhost:8083/api/health` | 返回 MySQL / Redis / Qdrant / Embedding / Rerank 实时状态 |
| **Swagger UI (OpenAPI 3)** | `http://localhost:8083/swagger-ui/index.html` | 支持 Bearer JWT 认证调试全部 REST 接口 |
| **Prometheus 指标** | `http://localhost:8083/actuator/prometheus` | 暴露 JVM 指标及自定义业务指标（RAG 检索耗时、工具调用计数） |
| **内置 MCP Server** | `http://localhost:8083/api/mcp-builtin/rpc` | 标准 Streamable HTTP JSON-RPC 2.0 运维工具端点（仅允许本机回环调用） |
| **Jaeger UI**（仅叠加 `docker-compose.tracing.yml`） | `http://localhost:16686` | 链路追踪瀑布图；OTLP 接收端口 `127.0.0.1:4317`（gRPC）/ `127.0.0.1:4318`（HTTP） |
| **Qdrant**（仅本机回环） | `http://localhost:6333` | 向量库 HTTP 接口，仅基础中间件调试时访问 |

---

## 6. 监控与告警接入（Prometheus + Grafana）

仓库 `ops/` 目录内置开箱即用的生产可观测配置：
- [`ops/prometheus.yml`](../ops/prometheus.yml)：采集 `backend:8083/actuator/prometheus` 全部业务与 JVM 指标
- [`ops/alert-rules.yml`](../ops/alert-rules.yml)：内置 4 条 SLO 告警规则（`QwenRerankCircuitBreakerOpen`、`HighRagSearchLatency`、`HighAgentToolErrorRate`、`HighJvmHeapUsage`）
- [`ops/grafana-dashboard.json`](../ops/grafana-dashboard.json)：直接导入 Grafana 即可展示 Rerank 熔断状态、工具调用成功率、Embedding L1/L2/Single-Flight 缓存命中拆解、分模式 RAG 延迟与 JVM 堆内存曲线

---

## 7. 生产环境安全建议

- **修改初始管理员密码**：内置演示账号 `admin` / `admin123` 仅供开箱体验，首次登录后应立即修改为强密码；生产环境应关闭演示账号播种（`DEMO_ADMIN_ENABLED=false`）。若 `prod` profile 下数据库尚无 `admin` 用户，则必须通过 `ADMIN_INITIAL_PASSWORD` 提供 ≥12 位且非常见弱口令的强密码，否则 `BootstrapDataInitializer` fail-fast 拒绝播种；切勿把生产管理员密码写入仓库、日志或文档。
- **覆盖只读账号默认密码**：`SQL_READONLY_DB_PASSWORD` 必须在 `.env` 中设置为强密码，并与库内 `agent_readonly` 账号密码保持一致；切勿使用 init 脚本内的开发默认密码 `AgentReadOnly#2026!`。
- **核对最小授权**：部署后执行 `SHOW GRANTS FOR 'agent_readonly'@'%';`，确认仅 8 张白名单表 `SELECT`，无全库通配授权、无 `sys_user` / `ai_model_provider` 访问权限、无写/DDL/DCL 权限。
- **其余密钥生产覆盖**：`JWT_SECRET`（建议 ≥64 字符随机串）、`CRYPTO_SECRET`（≥32 字节随机串）、`MYSQL_ROOT_PASSWORD` / `MYSQL_PASSWORD`、`REDIS_PASSWORD` 均不得保留 compose 内置开发默认值；模型 API Key 与 MCP 请求头经 AES-256-GCM 加密落库，加密主密钥需独立保管，**轮换前必须先重加密存量密文**（详见 [ops-runbook §4.1](./ops-runbook.md#41-生产加固状态与密钥轮换)）。

### 7.1 生产启动方式（prod override）

生产环境不要直接 `docker compose up`，而是叠加 `docker-compose.prod.yml` override 文件启动；该文件会强制激活 `prod` profile、开启强密钥启动校验（`SecuritySecretStrengthChecker`），并要求下列凭据必须在 `.env` 中显式提供，未设置时 Compose 直接报错，不回退到内置开发弱默认值：

```bash
# 先在 .env 中填好 JWT_SECRET / CRYPTO_SECRET / MYSQL_ROOT_PASSWORD / MYSQL_PASSWORD /
# REDIS_PASSWORD / SQL_READONLY_DB_PASSWORD（强随机值）
docker compose -f docker-compose.yml -f docker-compose.prod.yml up -d --build
```

- `SPRING_PROFILES_ACTIVE=prod` 与 `ENFORCE_STRONG_SECRETS=true`：启动期 `SecuritySecretStrengthChecker` 校验 JWT / AES（CRYPTO）密钥不得为源码内置公开默认值、不得为常见字典弱口令且长度 ≥32 字节；数据库主账号、Redis、只读账号密码不得为仓库内置默认或常见弱口令（只读账号留空属合法回退主数据源状态），命中即拒绝启动。启动成功日志含 `Secret strength check passed`。
- override 同时默认关闭演示管理员账号（`DEMO_ADMIN_ENABLED=false`）；本地开发、CI 与开箱体验仍使用基础 `docker-compose.yml`，保持默认密钥可直接启动。
- **腾讯云 `tx2c4g`（`124.220.175.242`）已于 2026-12-31 完成公网加固**：按 §3.1 的 4 文件叠加（`yml` + `prebuilt` + `sandbox` + `prod`）启动，全部密钥已换强随机值，默认 `admin123` 已失效，新管理员密码仅存于服务器 `~/agent-platform/ADMIN_CREDENTIALS.txt`（0600）。加固前全库与 `.env` 备份见 [ops-runbook §2.3](./ops-runbook.md#23-定时备份cron-示例)；密钥轮换与密文重加密步骤见 [ops-runbook §4.1](./ops-runbook.md#41-生产加固状态与密钥轮换)。

---

## 8. 运维脚本、一键门禁与国内镜像

### 8.1 一键门禁与部署自检

| 脚本 | 作用 | 用法 |
| :--- | :--- | :--- |
| `ops/verify-guards.ps1` | 串行跑契约交叉校验、环境变量/配置一致性校验、可观测配置校验，并对基础及各可选 override 组合做 `docker compose config -q` 静态校验；任一环节非零即非零退出，全过打印 `ALL GUARDS PASSED` | `powershell -ExecutionPolicy Bypass -File ops/verify-guards.ps1` |
| `ops/scripts/preflight-check.ps1` | 部署前只读自检：工具链可用性、`.env` 必填键非空与弱密码提醒、compose 语法、磁盘剩余空间、本机端口占用；缺工具/缺 `.env` 仅 WARN，存在 FAIL 项才退出 1 | `powershell -ExecutionPolicy Bypass -File ops/scripts/preflight-check.ps1` |
| `ops/dev.ps1` | 一键开发/运维入口（PowerShell 5.1 / 7 兼容），路径基于脚本自身目录解析，不依赖调用者当前目录 | 见下方参数说明 |

`ops/dev.ps1` 参数：

- `-Action`：`check`（默认，静态自检 + 门禁 + compose 静态校验）/ `test`（默认仅静态 + Node 守护脚本，前后端测试需显式开关）/ `up` / `down` / `restart` / `logs` / `ps` / `config`
- `-Prod` / `-Tracing` / `-Sandbox`：分别叠加 `docker-compose.prod.yml` / `docker-compose.tracing.yml` / `docker-compose.sandbox.yml`，可组合
- `-Build`：`up` 时附带 `--build`（默认不自动 pull / build）
- `-Backend` / `-Frontend` / `-IncludeMaven`：`test` 动作下显式开启后端 Maven / 前端 npm 测试链路
- `-EnvFile`：显式指定 env 文件；缺省时优先 `.env`，其次 `.env.example`，脚本不读取或打印 `.env` 密钥内容

示例：

```powershell
# 本地开发完整静态自检（不启动容器、不跑 Maven）
powershell -ExecutionPolicy Bypass -File ops/dev.ps1 -Action check

# 叠加追踪 + 生产编排做一次配置静态校验
powershell -ExecutionPolicy Bypass -File ops/dev.ps1 -Action config -Tracing -Prod
```

### 8.2 数据库备份 / 恢复 / 只读账号校验

Shell 脚本适配 Linux 与 Git Bash（Windows），密码一律通过 600 权限临时 cnf 经 `--defaults-extra-file` 传入，不进入命令行参数（避免出现在 `ps` 进程列表），退出时 `trap` 清理宿主机与容器内临时文件。

| 脚本 | 作用 | 用法要点 |
| :--- | :--- | :--- |
| `ops/scripts/backup-mysql.sh` | 对 `agent_platform` 做 `mysqldump` 逻辑备份并 gzip 落盘；产物校验非空（<1KB 视为异常）与 gzip 完整性；仅清理匹配 `${DB_NAME}_*.sql.gz` 且超保留期的本脚本产物 | 需提供 `MYSQL_ROOT_PASSWORD`（环境变量或 `--env-file`）；`--backup-dir` / `--retention-days` 可选 |
| `ops/scripts/restore-mysql.sh` | 把 `.sql.gz` 备份流经 `gunzip -c` 管道进容器内 `mysql` 客户端恢复；**必须同时提供 `--file` 与 `--confirm`**，缺任一参数只打印计划并以退出码 2 退出，不触碰数据库 | 恢复前建议先跑一次备份留存现状；恢复会覆盖目标库现有数据 |
| `ops/scripts/verify-readonly-user.sh` | 双向断言只读账号最小授权：8 张白名单表可 SELECT、`sys_user` / `ai_model_provider` 与写操作应被拒绝；全部符合预期退出 0，越权或连接失败退出 1，参数错误退出 2 | 密码取 `SQL_READONLY_DB_PASSWORD`（或 `--password`，不建议命令行明文传入） |

### 8.3 国内镜像加速（可选，不改动默认编排与 Dockerfile）

后端镜像构建阶段已在 `Dockerfile` 内置阿里云 Maven 中央仓库与 npmmirror 前端源；下列模板仅用于本机直接 `mvn` / `npm` 构建加速，不影响默认行为：

- **Maven**：`ops/maven-settings-cn.xml` 配置阿里云中央仓库镜像，本机命令行显式指定，不替换全局 `~/.m2/settings.xml`：

  ```bash
  mvn -s ops/maven-settings-cn.xml -B package -DskipTests
  ```

- **npm**：复制 `.npmrc.example` 为前端目录下的 `.npmrc` 启用 npmmirror 源：

  ```bash
  cp .npmrc.example frontend/.npmrc   # Windows: copy .npmrc.example frontend\.npmrc
  ```

