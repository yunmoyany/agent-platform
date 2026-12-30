# 环境变量 / 配置一致性校验（Env & Compose Config Guard）

本文档说明仓库内置的配置一致性校验脚本 `scripts/validate-env-compose.mjs` 的检查项、运行方式、CI 接入建议，以及本次对仓库的审计结论。

---

## 1. 背景与目标

上线前常见的配置事故：

- 代码（`application.yml`）引用了某个环境变量，但 `docker-compose.yml` 没有向 `backend` 服务注入，且应用侧也没有默认值兜底；
- compose 注入的变量名与 `application.yml` 实际书写的 `${VAR}` 名称漂移（例如应用用 `JWT_SECRET`，compose 传的是 `APP_JWT_SECRET`）；
- `.env.example` 未覆盖关键变量，新环境开箱即缺配置；
- MySQL 只读账号 / 主库账号 / Redis 的密码在 compose 默认值、init SQL 与后端默认值之间不一致，新容器连不上中间件；
- 仓库内残留随源码公开的开发默认弱密钥。

本脚本在 CI 与本地上线前静态拦截上述问题。**脚本只读，不修改任何项目文件；不读取、不打印根目录 `.env` 的真实密钥，所有密码类输出一律脱敏，只报「一致 / 不一致」。**

---

## 2. 运行方式

脚本为纯 Node.js 标准库实现，无第三方依赖，无需 `npm install`。

```bash
# 普通模式：ERROR 仅打印告警，退出码恒为 0（适合本地自查）
node scripts/validate-env-compose.mjs

# strict 模式：存在 ERROR 时退出码非零（供 CI 卡口）
node scripts/validate-env-compose.mjs --strict
```

- 退出码：`0` = 无 ERROR；`1` = strict 模式下存在 ERROR。
- 脚本以自身位置定位项目根目录（`<root>/scripts/` 的上一级），可在仓库任意工作目录下通过相对路径调用。
- 输入文件：
  - `backend/src/main/resources/application.yml`
  - `docker-compose.yml`（若存在一并解析 `docker-compose.prebuilt.yml`）
  - `.env.example`
  - `ops/mysql/init/01-readonly-user.sql`

> 注意：变量名以 `application.yml` 中实际书写的 `${VAR}` 为准做集合对比；脚本不做 Spring relaxed binding 的大小写 / 下划线归一。

---

## 3. 检查项说明

| 分组 | 检查内容 | 级别判定 |
| :--- | :--- | :--- |
| **A** | 解析 `application.yml` 中全部 `${VAR:default}` 占位符，列出变量名、是否有默认值及所在行号 | 信息清单 |
| **B** | 核对 compose `backend` 服务 `environment:` 注入的变量与 `application.yml` 引用变量是否对齐；应用引用但 compose 未注入且无默认值兜底 → **ERROR**；有默认开发值 → WARN / INFO | ERROR / WARN / INFO |
| **C** | 核对 `.env.example` 是否覆盖应用与 compose 引用的关键变量；未列出且应用侧、compose 侧均无默认值兜底 → **ERROR**；有默认开发值 → WARN / INFO；compose 经源变量（如 `DB_PASSWORD <- MYSQL_PASSWORD`）注入且源变量已在示例中 → OK | ERROR / WARN / INFO / OK |
| **D** | 凭证一致性核对（密码脱敏，仅报一致 / 不一致）：<br>D1 只读账号：compose `SQL_READONLY_DB_PASSWORD` 默认值 ↔ init SQL `CREATE USER` 密码 / 用户名；<br>D2 主库账号：`MYSQL_USER` / `MYSQL_PASSWORD` ↔ 后端 `DB_USERNAME` / `DB_PASSWORD` 默认值；<br>D3 Redis：redis 服务 `REDIS_PASSWORD` ↔ 后端 `REDIS_PASSWORD` 默认值 | 不一致 → ERROR |
| **E** | 扫描 compose 与 `application.yml` 中残留的公开硬编码弱密钥 / 弱密码默认值（明显弱口令如 `123456`，以及随仓库公开的开发默认密钥串），给出生产强校验建议。**非密钥开关 / 数值参数双重排除**：名称为 `ENFORCE_*`、`*_ENABLED`、`*_FAIL_OPEN`、`*_TIMEOUT_SECONDS`、`*_EXPIRATION_SECONDS`、`*_PER_MINUTE` 等开关/数值后缀的变量，以及默认值为布尔字面量 `true`/`false` 或纯整数的条目，不纳入密钥扫描；含 `PASSWORD`/`SECRET`/`API_KEY`/`CRYPTO`/`TOKEN`/`CREDENTIAL` 的真正密钥变量（含各 `*_API_KEY`）仍保留检查 | WARN |

---

## 4. 本次仓库审计结论（2026-12-30）

本次在 `fix/env-guard-false-positive` 工作树运行 `node scripts/validate-env-compose.mjs` 与 `--strict`，实跑结果：**ERROR=0，WARN=11，INFO=79，OK=64**，strict 模式退出码为 0。

WARN 构成（共 11 条，均不阻断启动）：

- **E 节开发默认密钥提示 10 条**：`application.yml` 4 条（`DB_PASSWORD`、`REDIS_PASSWORD`、`JWT_SECRET`、`CRYPTO_SECRET`），`docker-compose.yml` 6 条（`MYSQL_ROOT_PASSWORD`、`MYSQL_PASSWORD`、`REDIS_PASSWORD`、`SQL_READONLY_DB_PASSWORD`、`JWT_SECRET`、`CRYPTO_SECRET`）；
- **B 节映射提示 1 条**：`RERANK_API_KEY` 未由 compose 单独注入，回退应用侧嵌套默认值（复用 `EMBEDDING_API_KEY`）。

> 布尔开关 / 数值参数（如 `ENFORCE_STRONG_SECRETS`、`SQL_TOOL_ENABLED`、`JWT_BLACKLIST_FAIL_OPEN`、各 `*_PER_MINUTE` / `*_SECONDS`）已按名称后缀 + 值类型双重排除，不再误报为密钥。

### 4.1 阻断性问题（ERROR）

无。脚本未发现「应用引用但未注入且无默认值」「凭证密码不一致」类真实错位。

### 4.2 凭证一致性核对结果（已逐条核对，均一致）

| 核对项 | compose 侧证据 | 后端 / SQL 侧证据 | 结果 |
| :--- | :--- | :--- | :--- |
| D1 只读账号密码 | `docker-compose.yml:93` `SQL_READONLY_DB_PASSWORD` 默认值 | `ops/mysql/init/01-readonly-user.sql:18` `CREATE USER ... IDENTIFIED BY` 密码字面量 | **一致** |
| D1 只读账号用户名 | `docker-compose.yml:92` `SQL_READONLY_DB_USERNAME` 默认值 | `ops/mysql/init/01-readonly-user.sql:18` 用户名 `agent_readonly` | **一致** |
| D2 主库用户名 | `docker-compose.yml:9` `MYSQL_USER`、`:89` `DB_USERNAME` | `application.yml:13` `DB_USERNAME` 默认值 | **一致** |
| D2 主库密码 | `docker-compose.yml:10` `MYSQL_PASSWORD`、`:90` `DB_PASSWORD` | `application.yml:14` `DB_PASSWORD` 默认值 | **一致** |
| D3 Redis 密码 | `docker-compose.yml:39` / `:47` redis 服务 `REDIS_PASSWORD`、`:96` 后端 `REDIS_PASSWORD` | `application.yml:31` `REDIS_PASSWORD` 默认值 | **一致** |

### 4.3 已确认风险：仓库内残留的开发默认密钥（WARN，生产必须覆盖）

下列位置存在随源码公开的开发默认密钥串。本地开箱可用，但**生产环境必须通过 `.env` / 密钥管理服务注入强随机值，不得沿用内置默认值**：

| 文件 | 行号 | 变量 |
| :--- | :---: | :--- |
| `backend/src/main/resources/application.yml` | 14 | `DB_PASSWORD` |
| `backend/src/main/resources/application.yml` | 31 | `REDIS_PASSWORD` |
| `backend/src/main/resources/application.yml` | 55 | `JWT_SECRET` |
| `backend/src/main/resources/application.yml` | 57 | `CRYPTO_SECRET` |
| `docker-compose.yml` | 7 | `MYSQL_ROOT_PASSWORD` |
| `docker-compose.yml` | 10 | `MYSQL_PASSWORD` |
| `docker-compose.yml` | 39 | `REDIS_PASSWORD` |
| `docker-compose.yml` | 93 | `SQL_READONLY_DB_PASSWORD` |
| `docker-compose.yml` | 98 | `JWT_SECRET` |
| `docker-compose.yml` | 99 | `CRYPTO_SECRET` |

生产强校验建议：

- `JWT_SECRET`：≥ 64 字符的随机串（HS256），生产环境不得复用仓库内置值；
- `CRYPTO_SECRET`：32 字节 AES-256 随机密钥，更换后已加密的历史 `api_key_enc` 需同步迁移；
- `MYSQL_ROOT_PASSWORD` / `MYSQL_PASSWORD` / `SQL_READONLY_DB_PASSWORD` / `REDIS_PASSWORD`：强随机密码；只读账号密码修改后，需按 `ops/mysql/provision-readonly-user.sql` 流程在库内同步更新账号密码；
- CI 可在生产镜像构建前以 secret 注入上述变量，并在部署文档中明确「默认值仅供开发演示」。

### 4.4 观察项（非阻断，供后续优化参考）

- `application.yml:78` `RERANK_API_KEY` 嵌套回退到 `EMBEDDING_API_KEY`；`.env.example:51` 已列出该键（留空回退），但 compose 未单独注入。若百炼 API Key 缺失，Rerank 能力将随 Embedding Key 一并不可用，属设计内回退。
- 下列内部配置变量有应用侧默认值，但 compose 未注入，依赖默认值运行：`SERVER_PORT`、`REDIS_DB`、`JWT_EXPIRATION_SECONDS`、`RATE_LIMIT_CHAT_PER_MINUTE`、`RATE_LIMIT_AUTH_PER_MINUTE`、`RATE_LIMIT_EVAL_PER_MINUTE`、`RERANK_ENDPOINT`、`QDRANT_COLLECTION`、`KB_UPLOAD_DIR`。其中 `RERANK_MODEL`、`RERANK_ENABLED`、`SQL_TOOL_ENABLED`、`SQL_TOOL_QUERY_TIMEOUT_SECONDS` 已列入 `.env.example`；其余如生产需要覆盖，可再补充示例。
- （超出本脚本范围）Java 源码 `@Value` 注解中同样携带了与 `application.yml` 一致的开发默认密钥（`JwtUtil.java`、`CryptoUtil.java`）；另有部分 `@Value` 属性（语义缓存、分块参数等）未在 `application.yml` 中显式列出，仅以注解默认值兜底。后续可扩展本脚本一并扫描。

---

## 5. CI 接入建议

脚本无第三方依赖，CI 只需提供 Node 22。建议在 `.github/workflows/ci.yml` 中新增一个独立 job，与现有后端测试、前端构建、compose 校验并行：

```yaml
  env-config-guard:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v4
      - uses: actions/setup-node@v4
        with:
          node-version: '22'
      - name: Validate env / compose / config consistency
        run: node scripts/validate-env-compose.mjs --strict
```

卡口规则：

- `--strict` 模式下出现任一 ERROR（缺变量兜底、凭证密码不一致），job 失败并阻断合并；
- WARN（开发默认密钥、未注入但有默认值的内部配置）不阻断合并，仅在日志中留痕；
- 该步骤不依赖 Maven / Docker，不执行构建，耗时极短。

本地提交前自查：

```bash
node scripts/validate-env-compose.mjs --strict
```

---

## 6. 安全与边界说明

- 脚本只读：不写入、不修改、不删除任何项目文件；
- 不读取根目录 `.env`（真实密钥）；凭证比对基于 `application.yml`、compose 默认值与 init SQL 字面量，输出中密码类值脱敏为 `<redacted:N字符>`；
- 脚本仅解析本仓库约定的配置文件，不替代 `docker compose config` 的 schema 校验；现有 `docker-compose-validate` job 仍需保留。
