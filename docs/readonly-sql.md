# Text-to-SQL 专属只读数据源与账号级权限分离

本文说明内置 Text-to-SQL 工具的数据库访问隔离方案：**应用层 AST 白名单校验**与**数据库账号最小 SELECT 权限**双重防线，配套独立只读连接池与只读事务模板。

---

## 1. 架构概览

```
                        ┌──────────────────────────────────────────────┐
                        │  AgentTools.executeReadOnlySql()              │
                        └──────────────────────────────────────────────┘
                                         │
                 ① SafeSqlValidator.validateForTenant()
                    AST 解析 / 白名单 / 多租户重写 / LIMIT·OFFSET 封顶
                                         │
                                         ▼
                        ┌──────────────────────────────────────────────┐
                        │  sqlToolTxTemplate (TransactionTemplate)      │
                        │  PROPAGATION_REQUIRES_NEW · readOnly=true     │
                        │  timeout = app.sql-tool.query-timeout-seconds │
                        └──────────────────────────────────────────────┘
                                         │
                                         ▼
                        ┌──────────────────────────────────────────────┐
                        │  sqlToolJdbcTemplate (queryTimeout 同步生效) │
                        └──────────────────────────────────────────────┘
                                         │
              ┌──────────────────────────┴───────────────────────────┐
              ▼                                                     ▼
   专用只读连接池（Hikari）                              回退主数据源（只读事务模式）
   账号 agent_readonly · 仅 8 张白名单表 SELECT          未配置专用 username / enabled=false 时
```

- 专用池 Bean：`sqlToolDataSource` / `sqlToolJdbcTemplate` / `sqlToolTxTemplate`，集中在
  `backend/src/main/java/com/agent/platform/config/SqlToolDataSourceConfig.java`。
- 主数据源、主 `JdbcTemplate`、主事务管理器保持原有语义不变：
  - 主 `JdbcTemplate` 显式声明为 `@Primary`，按类型注入仍命中主库模板；
  - SQL 工具事务管理器在 `TransactionTemplate` 内部局部实例化，**不**注册为顶级
    `PlatformTransactionManager` Bean，不会顶替 Spring Boot 自动配置的主事务管理器。
- 连接池懒建连：`initializationFailTimeout=-1`，启动期不强制物理建连，无 MySQL 的测试/切片环境可正常启动；应用关闭时 Hikari 连接随 Bean 销毁自动关闭。

## 2. 双重防线

| 防线 | 位置 | 作用 |
| :--- | :--- | :--- |
| 第一道：应用 AST 校验 | `SafeSqlValidator`（JSqlParser） | 拒绝非 SELECT、加锁读、堆叠语句、危险函数、跨库/系统库访问；白名单表校验；注入 `user_id = <租户>` 行级隔离；LIMIT ≤ 50 / OFFSET ≤ 1000 封顶 |
| 第二道：数据库账号最小权限 | MySQL 账号 `agent_readonly` | 仅对白名单 8 张表授予 `SELECT`；无写权限、无 DDL/DCL、不可访问 `sys_user`（密码哈希）、`ai_model_provider`（`api_key_enc` 加密密钥列）等敏感表 |

即使应用层 AST 校验被绕过（理论上的漏洞），数据库账号层面也读不到敏感表，写操作同样被数据库拒绝。

**授权表集合**（与 `SafeSqlValidator.ALLOWED_TABLES` 一致，单测 `ReadOnlyGrantScriptTest` 做集合相等断言）：

`ai_session`、`ai_message`、`ai_knowledge_base`、`ai_document`、`ai_tool_log`、`ai_agent`、`ai_eval_run`、`demo_city`。

> 安全边界：行级多租户隔离（只能看到自己 `user_id` 的数据）仍由应用层 AST 重写保证；只读账号本身不做行级过滤。`ai_message` 等表中的业务内容按白名单 SELECT 授权，Text-to-SQL 仅用于统计分析。

## 3. 配置项

### 3.1 应用配置（`application.yml`，前缀 `app.sql-tool`）

| 配置键 | 环境变量 | 默认值 | 说明 |
| :--- | :--- | :--- | :--- |
| `app.sql-tool.enabled` | `SQL_TOOL_ENABLED` | `true` | 是否启用专用只读连接池 |
| `app.sql-tool.query-timeout-seconds` | `SQL_TOOL_QUERY_TIMEOUT_SECONDS` | `5` | 语句查询超时（秒），同时作用于 JDBC 模板与事务超时；`0`/负数回退默认 `5`，超过 `30` 秒封顶 |
| `app.sql-tool.allowed-tables` | `SQL_TOOL_ALLOWED_TABLES` | 上述 8 张分析表 | 动态表白名单（逗号分隔），第二道 AST 护栏校验；`sys_user` / `ai_model_provider` 为硬禁表，误配也会被拒绝 |
| `app.sql-tool.masked-columns` | `SQL_TOOL_MASKED_COLUMNS` | `password,api_key,apikey,secret,token,access_key,phone,email` | 结果自动脱敏列（逗号分隔），按列名归一化匹配，命中列值替换为 `***MASKED***` |
| `app.sql-tool.slow-query-ms` | `SQL_TOOL_SLOW_QUERY_MS` | `2000` | 慢查询阈值（毫秒），超过则计数 `sql.tool.slow` 并打 WARN 摘要日志（不含 SQL 明文/参数/结果） |
| `app.sql-tool.datasource.url` | `DB_URL` | 主库 URL | 专用池 JDBC URL |
| `app.sql-tool.datasource.username` | `SQL_READONLY_DB_USERNAME` | 空 | 专用只读账号；**留空即回退主数据源** |
| `app.sql-tool.datasource.password` | `SQL_READONLY_DB_PASSWORD` | 空 | 专用只读账号密码 |
| `app.sql-tool.datasource.driver-class-name` | — | `com.mysql.cj.jdbc.Driver` | JDBC 驱动 |
| `app.sql-tool.datasource.maximum-pool-size` | — | `4` | 专用池最大连接数 |
| `app.sql-tool.datasource.minimum-idle` | — | `1` | 专用池最小空闲连接 |
| `app.sql-tool.datasource.connection-timeout` | — | `5000` | 获取连接超时（ms） |
| `app.sql-tool.datasource.max-lifetime` | — | `1800000` | 连接最大生命周期（ms） |
| `app.sql-tool.datasource.read-only` | — | `true` | 连接是否标记只读 |

### 3.2 回退机制

- `enabled=false`，或专用 `username` 为空：SQL 工具直接复用主数据源，仅在自身的只读 `TransactionTemplate`（`REQUIRES_NEW`）中执行；不影响其它业务事务，也不额外建池。
- 专用池建连失败不影响应用启动（懒建连 + 超时控制）；首个查询失败时按既有工具异常路径返回提示。

## 4. 部署与授权

### 4.1 新环境（数据卷为空，容器首次初始化）

`docker-compose.yml` 已将 `./ops/mysql/init` 以只读方式挂载到 `/docker-entrypoint-initdb.d/`。initdb 在后端 Flyway 建表**之前**执行，此刻 8 张业务表尚未创建，因此 `01-readonly-user.sql` 只创建 `agent_readonly` 账号并定义一个 `SQL SECURITY DEFINER` 授权补齐存储过程（过程内逐表查 `information_schema.tables`，仅对已存在的表授权、缺表跳过，避免 MySQL 8.0 ERROR 1146 中止首启）；后端启动、Flyway 建表完成后由 `common/ReadonlyGrantInitializer` 回调该过程补齐 8 张白名单表的 `SELECT`。backend 环境变量默认注入 `SQL_READONLY_DB_USERNAME=agent_readonly` 与开发默认密码。

> 脚本内的开发默认密码 `AgentReadOnly#2026!` 仅供开箱演示，**生产必须修改**：在 `.env` 中设置 `SQL_READONLY_DB_PASSWORD`，并按 4.2 流程在库内同步更新密码。

### 4.2 已有数据卷（手动授权，必做）

`docker-entrypoint-initdb.d/` 只在数据卷为空、容器首次启动时执行一次；已有数据卷的部署不会再跑 init 脚本，必须手动执行：

```bash
# 1. 编辑 ops/mysql/provision-readonly-user.sql，把 <REPLACE_WITH_READONLY_PASSWORD> 替换为强密码
#    （若数据库名不是 agent_platform，同步替换 GRANT 语句中的 schema 名）

# 2. 用具备 GRANT 权限的账号执行
mysql -h <mysql-host> -P 3306 -u root -p agent_platform \
    < ops/mysql/provision-readonly-user.sql

# 3. backend 环境变量保持同一账号密码
#    SQL_READONLY_DB_USERNAME=agent_readonly
#    SQL_READONLY_DB_PASSWORD=<与脚本中同一密码>
```

### 4.3 验证授权

```sql
SHOW GRANTS FOR 'agent_readonly'@'%';
```

结果应仅列出上述 8 张白名单表的 `SELECT`，不应出现 `agent_platform.*`、`sys_user`、`ai_model_provider` 或任何写权限。

## 5. 相关文件

| 文件 | 说明 |
| :--- | :--- |
| `backend/.../config/SqlToolProperties.java` | `app.sql-tool` 配置属性绑定 |
| `backend/.../config/SqlToolDataSourceConfig.java` | 专用只读池 / 只读 JdbcTemplate / 只读事务模板装配 |
| `backend/.../tool/AgentTools.java` | SQL 查询切换到专用模板与事务（AST 校验与租户上下文逻辑不变） |
| `backend/.../common/ReadonlyGrantInitializer.java` | 应用启动后回调授权补齐存储过程，幂等补齐只读账号白名单表 `SELECT`；失败仅 WARN 不阻断启动 |
| `ops/mysql/init/01-readonly-user.sql` | 空数据卷首启建号 + 定义 DEFINER 授权补齐过程（缺表跳过，后端启动后回调） |
| `ops/mysql/provision-readonly-user.sql` | 已有数据卷手动授权脚本（占位符密码） |
| `backend/src/test/java/.../config/SqlToolDataSourceConfigTest.java` | 回退规则、只读池、模板超时与 Bean 定义不变量测试 |
| `backend/src/test/java/.../tool/AgentToolsReadOnlyExecutionTest.java` | SQL 经只读事务模板 + 专用模板执行、校验失败不触库测试 |
| `backend/src/test/java/.../tool/ReadOnlyGrantScriptTest.java` | 授权脚本表集合与白名单一致、无敏感表/通配符授权测试 |

## 6. 排错提示

- **工具报“SQL 安全校验或执行失败”且账号为 `agent_readonly`**：先确认授权脚本已执行、`SHOW GRANTS` 只含 8 张白名单表；再检查专用池环境变量是否与库内账号一致。
- **启动后其它业务注入 `JdbcTemplate` 报候选歧义/缺失**：确认主 `JdbcTemplate` Bean 保持 `@Primary`（`SqlToolDataSourceConfig` 内已声明），且未额外注册 `PlatformTransactionManager` Bean。
- **无 MySQL 的本地单测环境**：专用池懒建连，不会在启动期连库；回退主数据源模式下也只在真正执行查询时获取连接。

## 7. 生产加固：动态白名单、敏感列脱敏与慢查询指标

在第一道 `SafeSqlValidator` AST 校验之后、JDBC 执行之前，叠加以下应用层加固（`SafeSqlValidator` 本身保持不变）：

### 7.1 动态表白名单 + 硬禁敏感表兜底

- 第二道护栏 `SqlToolTableGuard` 复用 JSqlParser 重新遍历完整 AST（JOIN、派生表、IN/EXISTS 子查询、WITH CTE），要求每张物理表都落在 `app.sql-tool.allowed-tables` 动态白名单内。
- 硬禁集合 `HARD_DENIED_TABLES = {sys_user, ai_model_provider}` **不可通过配置放开**：即使管理员误把它们写进白名单，或使用 schema 前缀（`agent_platform.sys_user`）、反引号包裹、大小写/下划线/连字符变体，也会被拒绝，避免密码哈希、供应商加密密钥泄露。
- 表名匹配归一化：去 schema 前缀、去反引号/引号、忽略大小写、忽略下划线/连字符/空格。

### 7.2 敏感列结果脱敏

- `SqlResultMasker` 在结果行返回 LLM 之前按**列名**脱敏：命中 `masked-columns` 的列值统一替换为 `***MASKED***`，非敏感列及其原值不动；敏感列的 `NULL` 同样掩码，避免推断密钥是否存在。
- 按列名匹配，因此 `SELECT *` 同样生效（结果集携带具体列名即可命中）。列名匹配同样做大小写/下划线/连字符归一化（`api_key`、`APIKEY`、`Api-Key` 视为同一列）。

### 7.3 查询超时、行数上限与慢查询指标

- 语句超时取 `query-timeout-seconds` 并做安全钳制：`0`/负数回退默认 `5` 秒，超过 `30` 秒封顶；同时作用于 JDBC 模板 `Statement.setQueryTimeout` 与只读事务超时。
- JDBC 模板设置行数上限 `setMaxRows(50)`，与 AST `LIMIT ≤ 50` 互为兜底；连接与事务均标记只读（`Connection.setReadOnly(true)` + 只读 `REQUIRES_NEW` 事务）。
- 可选注入 `MeterRegistry`（为空时回退内存空实现，不影响启动与执行）：

| 指标名 | 类型 | 标签 | 说明 |
| :--- | :--- | :--- | :--- |
| `sql.tool.query` | Timer | `outcome=success\|error` | 单次只读 SQL 执行耗时 |
| `sql.tool.slow` | Counter | — | 达到 `slow-query-ms` 阈值的慢查询计数 |

- 慢查询仅打 WARN 摘要日志：耗时（ms）与 SQL 长度，**不打印 SQL 明文、绑定参数或敏感结果**。

### 7.4 相关测试

| 测试类 | 覆盖点 |
| :--- | :--- |
| `common/SqlToolTableGuardTest.java` | 动态白名单放行/拒绝、硬禁表 schema/反引号/大小写绕过、CTE 与子查询、非 SELECT 与语法失败 fail-closed |
| `common/SqlResultMaskerTest.java` | 敏感列掩码、列名归一化变体、`NULL` 处理、多行结果、`SELECT *` 按列名命中 |
| `config/SqlToolPropertiesTest.java` | 默认白名单/脱敏列集合、超时钳制边界、归一化匹配 |
| `config/SqlToolDataSourceHardeningTest.java` | JDBC 行数上限、超时钳制（0/负数/超 30s）、只读事务标记 |
| `tool/AgentToolsSqlHardeningTest.java` | 成功/失败计时器标签、失败零 DB 交互、窄白名单拒绝、慢查询计数、旧构造器空依赖兼容 |

## Wave 3 安全加固补充（`fix/sql-tenant-guard-bypass`）

1. **CTE 词法作用域隔离（修复高危跨租户与硬黑名单绕过）**：新增 `SqlAstScopeWalker` 统一驱动 `SafeSqlValidator` 与 `SqlToolTableGuard`，CTE 名称严格按 SQL 词法可见范围解析（仅对同一 `WITH` 列表中**已声明**的 CTE 及外层作用域可见；非递归 CTE 在自身定义体内以及前序 CTE 对后序 CTE 的前向引用一律按**物理表**处理）。彻底封堵 `WITH a AS (SELECT * FROM ai_message), ai_message AS (SELECT id FROM demo_city) SELECT * FROM a` 等绕过租户 `user_id` 注入或访问 `sys_user` / `ai_model_provider` 的攻击。同时拦截 `TABLE <t>` 简写、`INTO TEMPORARY TABLE`、PIVOT/非标准 FROM 结构（失败关闭）。
2. **敏感列反别名绕过**：`SqlToolTableGuard.checkAllowed(sql, allowed, masked)` 新增 AST 投影检查——敏感列（或表达式中引用的敏感列）不得以未脱敏的别名或表达式标签返回（`SELECT phone AS p`、`CONCAT(phone,'') AS x`、标量子查询改名均拒绝；直接写原列名、`COUNT(phone)`、`SELECT *` 正常允许，结果集仍由 `SqlResultMasker` 二次兜底脱敏）。
3. **默认脱敏列扩充**：`DEFAULT_MASKED_COLUMNS` 补齐真实密码列与密文列 `password_hash`、`api_key_enc` 以及可能包含用户密钥/工具入参/代码输出的 `tool_params`、`tool_result`（共 12 项）。
4. **错误信息零泄露**：`executeReadOnlySql` 校验失败与数据库执行异常均返回**固定开发者文案**（完整堆栈仅写服务端日志），不再向模型 / SSE `tool_end` 预览 / `ai_tool_log` 回传 JDBC URL、内网 IP、库名表名或连接串密码参数。
