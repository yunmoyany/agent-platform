# 运维手册（Ops Runbook）

本手册配套 `ops/scripts/` 下的运维脚本，覆盖数据库备份/恢复、只读账号权限自检、部署前环境预检，以及常见中间件故障下的系统行为与排查思路。

> 服务名、端口、库名、卷名均与仓库根目录 `docker-compose.yml` 对齐；如 compose 配置调整，请同步更新本手册。

## 1. 服务与资源速查

| 组件 | 容器名 | 宿主机端口 | 数据卷 | 说明 |
| :--- | :--- | :--- | :--- | :--- |
| MySQL 8.0 | `agent-mysql` | `127.0.0.1:3306` | `mysql_data` | 业务库，默认库名 `agent_platform` |
| Redis 7.4 | `agent-redis` | `127.0.0.1:6379` | `redis_data` | 限流计数、JWT 黑名单、HITL 跨实例唤醒、语义缓存 |
| Qdrant | `agent-qdrant` | `127.0.0.1:6333` | `qdrant_data` | 知识库向量库 |
| 后端 | `agent-backend` | `127.0.0.1:8083` | `kb_uploads` | Spring Boot，健康检查 `GET /api/health` |
| 前端 | `agent-frontend` | `${WEB_PORT:-8080}:80` | — | Nginx 静态资源 |

- 备份产物默认输出到运行目录下的 `./backups/`，命名 `agent_platform_YYYYmmdd_HHMMSS.sql.gz`。
- 健康聚合端点：`http://<host>:8083/api/health`，返回 mysql / redis / qdrant / embedding / rerank 实时状态。

## 2. 脚本清单

| 脚本 | 类型 | 作用 |
| :--- | :--- | :--- |
| `ops/scripts/backup-mysql.sh` | Bash（Linux / Git Bash） | 在线逻辑备份 MySQL 业务库，gzip 压缩，校验非空与完整性，按保留期清理旧备份 |
| `ops/scripts/restore-mysql.sh` | Bash | 从 `.sql.gz` 备份恢复；双参数确认（`--file` + `--confirm`）防误覆盖 |
| `ops/scripts/verify-readonly-user.sh` | Bash | 校验 Text-to-SQL 只读账号 `agent_readonly` 的最小授权（白名单可读、敏感表与写操作被拒） |
| `ops/scripts/preflight-check.ps1` | PowerShell 5.1+ | Windows 部署前只读自检：工具链、`.env` 必填键、compose 语法、磁盘空间、端口冲突 |

### 2.1 备份数据库（backup-mysql.sh）

```bash
# 基本用法（从 .env 读取 MYSQL_ROOT_PASSWORD / MYSQL_DATABASE）
./ops/scripts/backup-mysql.sh --env-file .env

# 自定义容器名、保留天数与备份目录
./ops/scripts/backup-mysql.sh --env-file .env \
    --container agent-mysql \
    --database agent_platform \
    --retention-days 14 \
    --backup-dir ./backups
```

行为与安全要点：

- `set -euo pipefail`，任一步失败立即中止；
- 密码写入权限 `600` 的临时 `cnf`（`[client] password=...`），通过 `--defaults-extra-file` 读取，**不出现在 `ps` 命令行参数中**；临时文件在 `EXIT` 时由 `trap` 清理（宿主机与容器内均清理）；
- `mysqldump` 使用 `--single-transaction`（InnoDB 一致性快照不锁表）、`--routines`、`--triggers`、`--set-gtid-purged=OFF`（不写入 `gtid_purged`，避免新实例恢复时 GTID 重置报错）；
- 备份落盘后校验：文件非空、≥ 1KB、`gzip -t` 完整性通过；
- 清理仅匹配 `agent_platform_*.sql.gz` 命名模式且超过保留期的文件，删除前打印清单；**不触碰任何其他文件或数据卷**。

### 2.2 恢复数据库（restore-mysql.sh）

```bash
# 第一步：只打印操作计划，不触碰数据库（退出码 2）
./ops/scripts/restore-mysql.sh --file ./backups/agent_platform_20260101_030000.sql.gz

# 第二步：确认备份来源与环境无误后，追加 --confirm 执行
./ops/scripts/restore-mysql.sh --file ./backups/agent_platform_20260101_030000.sql.gz --confirm --env-file .env
```

行为与安全要点：

- 缺少 `--file` 或 `--confirm` 任一参数时，**只打印计划并以退出码 2 退出**，不执行恢复；
- 恢复前脚本会提示先跑一次 `backup-mysql.sh` 留存现状快照；正式执行前请确认备份来源、库名与目标环境一致；
- 恢复流为 `gunzip -c <file>.sql.gz | docker exec -i mysql`，不在宿主机解压落盘 SQL；密码同样走临时 `cnf` 传递；
- 恢复完成后：重启后端刷新连接池（`docker compose restart backend`），核对 Flyway 迁移版本与业务表数据，并访问 `/api/health` 确认各组件 UP。

### 2.3 定时备份（cron 示例）

每天凌晨 3:00 执行备份，日志追加到 `backups/backup.log`：

```cron
# 分 时 日 月 周  命令
0 3 * * *  cd /opt/agent-platform && /usr/bin/bash ops/scripts/backup-mysql.sh --env-file .env >> backups/backup.log 2>&1
```

注意事项：

- 运行账号需有 docker 执行权限与 `./backups` 目录写权限；
- 保留期由 `--retention-days`（默认 14）控制，磁盘容量不足时优先缩短保留期，不要手工删除未按命名规则生成的文件；
- 建议定期把 `./backups/` 异地副本一份；备份文件含业务数据，目录权限应限制为仅运维账号可读。

### 2.4 备份恢复演练（建议每季度一次）

1. 在预发/隔离环境执行一次 `backup-mysql.sh`，记录产物路径与大小；
2. 核对备份文件可通过 `gzip -t` 校验，且 `SHOW TABLES` 数量与生产一致；
3. 在隔离库执行 `restore-mysql.sh --file <备份> --confirm`，观察恢复过程无报错；
4. 重启后端，检查 Flyway 版本、登录链路、知识库列表与消息记录是否符合预期；
5. 演练记录：备份时间、文件大小、恢复耗时、核对结果、发现的问题。

### 2.5 只读账号权限验证（verify-readonly-user.sh）

```bash
export SQL_READONLY_DB_PASSWORD='<只读账号强密码>'
./ops/scripts/verify-readonly-user.sh --env-file .env --container agent-mysql
```

验证项（退出码 `0` 表示全部符合预期；`1` 表示存在越权或连接异常；`2` 表示参数错误）：

1. `SHOW GRANTS` 输出留档；
2. 白名单 8 张表（`ai_session`、`ai_message`、`ai_knowledge_base`、`ai_document`、`ai_tool_log`、`ai_agent`、`ai_eval_run`、`demo_city`）执行 `SELECT ... LIMIT 1`，预期成功；
3. 敏感表 `sys_user`、`ai_model_provider` 执行 `SELECT COUNT(*)`，**预期被拒绝**；若竟然查询成功，脚本判失败并非零退出；
4. 对 `demo_city` 执行 `DELETE ... WHERE 1=0`（永假条件，不删除任何行），**预期被拒绝**；写操作若成功即判定授权越界。

> 账号授权脚本见 `ops/mysql/init/01-readonly-user.sql`（空卷首启自动执行）与 `ops/mysql/provision-readonly-user.sql`（已有数据卷手动授权）。

### 2.6 部署前自检（preflight-check.ps1）

```powershell
# 在仓库根目录执行（-ProjectDir 可省略，默认取脚本上级两级目录）
powershell -ExecutionPolicy Bypass -File ops/scripts/preflight-check.ps1

# 指定仓库根目录
powershell -ExecutionPolicy Bypass -File ops/scripts/preflight-check.ps1 -ProjectDir D:\path\to\agent-platform
```

检查项：

- `java` / `mvn` / `node` / `docker compose` 可用性与版本（缺失仅 WARN，不抛未捕获异常）；
- `.env` 是否存在、必填键（`MYSQL_ROOT_PASSWORD`、`MYSQL_PASSWORD`、`REDIS_PASSWORD`、`JWT_SECRET`、`CRYPTO_SECRET`）是否非空；**只判断键存在与非空，不回显任何密钥值**；命中内置默认/占位弱密码时给出 WARN；
- `docker compose config -q` 语法校验（该命令不依赖 daemon 启动）；
- 项目所在磁盘剩余空间（低于 5GB 告警）；
- 端口 `8080` / `8083` / `3306` / `6379` 本机占用冲突检测；
- 汇总输出 `PASS / WARN / FAIL` 彩色结果；存在 FAIL 时退出码 `1`，否则 `0`（允许仅 WARN）。

## 3. 故障排查清单

### 3.1 Redis 宕机时的系统行为

| 功能 | 降级行为 | 备注 / 处置 |
| :--- | :--- | :--- |
| 接口限流 | Redis 不可用时，限流过滤器自动切换到**有界内存滑动窗口**本地兜底（`RATE_LIMIT_LOCAL_FALLBACK_ENABLED` 默认 `true`），不会放开闸门；多副本下各实例独立计数，精度下降 | 内存桶数量有上限（2000 key），溢出时清空本地计数器；Redis 恢复后计数自动回到分布式窗口 |
| JWT 黑名单 | 黑名单查询失败时按 `JWT_BLACKLIST_FAIL_OPEN` 处理：默认 `true`（fail-open，假定 token 有效放行，避免 Redis 故障导致全站不可用）；设为 `false` 则 fail-closed，视为吊销并丢弃认证 | 安全等级要求高的环境可显式设 `false`，需接受 Redis 故障时登出/黑名单立即失效的代价 |
| HITL 人工审批 | 审批决定以 **MySQL CAS 落库为准**（DB 对账兜底）；Redis Pub/Sub 频道 `agent:hitl:resolved` 仅用于多副本跨实例唤醒；本地 fast-path 先唤醒本实例挂起线程，Pub/Sub 失败仅告警，单实例审批流不受影响 | 多副本部署下 Redis 中断期间，其他副本可能延迟收到唤醒；审批状态以重新查库结果为准 |
| 语义缓存 / 其他缓存 | Redis 中断后缓存未命中，回源计算；不影响主链路可用性 | 观察后端日志中缓存未命中与回源耗时 |

排查入口：`GET /api/health` 中 `redis` 字段；后端日志检索 `Redis` / `blacklist` / `fallback` 关键字。

### 3.2 Qdrant / 向量检索不可用时

- 健康检查：`/api/health` 中 `qdrant=DOWN`；整体状态仅当 **MySQL 与 Qdrant 均 UP** 时为 `UP`，否则 `DEGRADED`（Redis 单点 DOWN 不翻转整体状态）。
- 混合检索（默认 `HYBRID_RERANK`）：向量路调用失败会抛出 RAG 错误；**代码未做向量路自动降级到纯关键词**。应急兜底：在知识库检索时选择 `KEYWORD` 模式，走 MySQL 关键词召回；`VECTOR` 模式下 Qdrant 不可用即检索失败。
- Embedding 未配置时，健康检查 `embedding.configured=false`；此时向量入库与向量检索均不可用，需配置 `EMBEDDING_API_KEY`。
- Rerank（`gte-rerank-v2`）受 Resilience4j 熔断保护：熔断 OPEN 时在 <1ms 内短路，回退到 Stage-1 RRF 排序结果（跳过神经精排），避免上游故障拖垮线程池；健康检查 `rerank.circuitState` 可查看熔断状态。

### 3.3 MySQL 不可用时

- 健康检查 `mysql=DOWN`，整体状态 `DEGRADED`；业务写读接口报错。
- 处置：先 `docker compose ps` 确认 `agent-mysql` 状态与日志；数据卷 `mysql_data` 未损坏时优先重启容器；必要时用最近的 `./backups/` 产物按 2.2 节恢复。
- 恢复后重启后端，确认 Flyway 迁移记录与业务表数据一致。

### 3.4 常见自检命令

```bash
# 容器与健康状态
docker compose ps
curl http://127.0.0.1:8083/api/health

# 实时查看后端日志
docker compose logs -f backend

# 只读账号授权复核
./ops/scripts/verify-readonly-user.sh --env-file .env
```

## 4. 安全注意事项

- 所有脚本不把数据库密码写入命令行参数；临时凭证文件 `600` 权限并在退出时清理。
- `.env` 已被 `.gitignore` 忽略，严禁提交；生产环境必须替换 `docker-compose.yml` 中全部内置默认密码与 `JWT_SECRET` / `CRYPTO_SECRET`，并设置 `ENFORCE_STRONG_SECRETS=true` 启动期强校验。
- 恢复操作属高危变更：先备份现状、确认备份来源与目标环境，再带 `--confirm` 执行。
- 备份目录含业务数据，访问权限按最小可读原则收敛，并定期异地副本。

## 5. 一键开发脚本与国内镜像加速

### 5.1 `ops/dev.ps1` 一键开发 / 运维入口

PowerShell 5.1 / 7 兼容；所有路径基于脚本所在目录解析，不依赖调用时的当前目录。

```powershell
# 部署前综合自检（Docker CLI 探测 + compose 静态校验 + preflight 自检 + Node 守护脚本）
powershell -ExecutionPolicy Bypass -File ops/dev.ps1 -Action check

# 仅跑静态 + Node 守护脚本（秒级，默认不触发前后端构建/测试）
powershell -ExecutionPolicy Bypass -File ops/dev.ps1 -Action test

# 显式跑前端 / 后端测试（后端需本机 JDK 21 + Maven；缺省跳过）
powershell -ExecutionPolicy Bypass -File ops/dev.ps1 -Action test -Frontend
powershell -ExecutionPolicy Bypass -File ops/dev.ps1 -Action test -Backend

# 启动 / 停止 / 重启 / 日志 / 状态（透传给 docker compose；up 默认不自动 build，加 -Build 才 --build）
powershell -ExecutionPolicy Bypass -File ops/dev.ps1 -Action up -Prod -Tracing -Build
powershell -ExecutionPolicy Bypass -File ops/dev.ps1 -Action logs
powershell -ExecutionPolicy Bypass -File ops/dev.ps1 -Action ps
powershell -ExecutionPolicy Bypass -File ops/dev.ps1 -Action restart
powershell -ExecutionPolicy Bypass -File ops/dev.ps1 -Action down
```

参数说明：

| 参数 | 作用 |
| :--- | :--- |
| `-Action` | `check`（默认）/ `test` / `up` / `down` / `restart` / `logs` / `ps` / `config` |
| `-Prod` | 叠加 `docker-compose.prod.yml`（生产强密钥校验） |
| `-Tracing` | 叠加 `docker-compose.tracing.yml`（OTel Collector + Jaeger） |
| `-Mirrors` | 叠加 `docker-compose.mirrors.yml`（仅当该文件存在时；国内镜像可选覆盖层） |
| `-EnvFile` | 显式指定 env 文件；缺省优先 `.env`，其次 `.env.example`（脚本不读取、不打印真实密钥内容） |
| `-Backend` / `-Frontend` | `test` 动作下分别启用后端 Maven 测试 / 前端 npm 测试 |
| `-Build` | `up` 动作附带 `--build` |

### 5.2 `ops/verify-guards.ps1` 三层门禁串行校验

串行执行契约交叉校验、环境变量/配置一致性校验、可观测配置校验，并对 compose 基础编排及存在的可选覆盖（tracing / mirrors / prebuilt）做 `config -q` 静态校验；任一环节非零即失败退出，全部通过输出 `ALL GUARDS PASSED`。

```powershell
powershell -ExecutionPolicy Bypass -File ops/verify-guards.ps1
```

### 5.3 国内镜像加速配置（可选叠加，不改动生产 Dockerfile）

- **Maven（本机直接构建后端时）**：`ops/maven-settings-cn.xml` 配置阿里云中央仓库镜像，用法：

  ```bash
  mvn -s ops/maven-settings-cn.xml -B package -DskipTests
  ```

  后端 `backend/Dockerfile` 已在镜像构建阶段内置阿里云 Maven 镜像，容器构建无需挂载本文件；该 settings 主要用于本机 `mvn` 直接构建与离线排查。

- **npm（本机直接安装前端依赖时）**：复制模板 `.npmrc.example` 为 `frontend/.npmrc` 后生效（`registry=https://registry.npmmirror.com`）；前端 `frontend/Dockerfile` 已在构建阶段切换 npmmirror 源，无需额外 compose 覆盖。

- **Compose 镜像覆盖层**：现有 `backend/Dockerfile` / `frontend/Dockerfile` 未暴露 Maven settings / npm registry 的 build-arg，因此本仓库不提供会塞入无效 ARG 的 `docker-compose.mirrors.yml`；容器镜像构建直接沿用 Dockerfile 内置镜像源。内存受限或本机无法构建时，按 `docker-compose.prebuilt.yml` 模式先在本机产出构建产物，再用预编译编排一键部署。
