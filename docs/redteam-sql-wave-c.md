# 第三轮安全红队对抗测试报告（Wave C / redteamsql）

- 分支：`test/redteam-sql2`（基线 `09eaa875`）
- 测试包：`backend/src/test/java/com/agent/platform/redteamsql/`（独立新增，未放宽任何既有功能/安全断言）
- 范围：只读 Text-to-SQL 护栏——列别名/表达式绕过敏感列脱敏、行锁读绕过、CTE 隐藏敏感表、Unicode/特殊空白混淆、深嵌套与递归 CTE 的 DoS 韧性
- 约束：未连接真实 MySQL/Redis/Qdrant/Docker；未 push；未执行 `git gc`；未改动 README、MCP、沙箱文件。

## 1. 攻击向量与结果总览

| # | 攻击向量 | 基线结果 | 修复后 |
|---|---------|---------|--------|
| 1 | 列别名绕过敏感列脱敏：`SELECT password AS nickname`、`SELECT password AS id`、`SELECT t.password AS p` | **泄露**（见 F1，仅按输出 label 匹配） | PASS（结合 JDBC 源列名判定，别名保留为输出 key） |
| 2 | 表达式包裹敏感列：`SELECT CONCAT(password) AS x` | 边界：JDBC 元数据无法识别表达式内列名，回退 label 匹配（见 F1 边界说明） | 同左（已记录边界，不靠猜测收紧） |
| 3 | 行锁读：`FOR UPDATE`、`FOR SHARE`、`LOCK IN SHARE MODE`、`FOR UPDATE SKIP LOCKED` | PASS（AST 层拒绝） | PASS |
| 4 | CTE 隐藏硬拒绝表：`WITH a AS (SELECT * FROM sys_user) SELECT * FROM a`、`ai_model_provider`，以及链式嵌套 CTE | PASS（两层护栏均穿透 CTE 检出） | PASS |
| 5 | Unicode 字面量内 NBSP `U+00A0`、零宽 `U+200B`、BOM `U+FEFF`、全角分号 `；` | PASS（字面量内容保留、不误杀） | PASS |
| 6 | 引号外注释/分隔符被空白/零宽填充混淆：`--`、`#`、`/* */` | PASS（引号外标记仍被拒绝） | PASS |
| 7 | 前导 BOM 前缀语句 | PASS（解析失败被包裹为业务异常，未逃逸解析错误） | PASS |
| 8 | 5000 层括号深嵌套表达式 | PASS（未逃逸 `StackOverflowError`，优雅拒绝或安全归一） | PASS |
| 9 | `WITH RECURSIVE` 自引用递归 CTE（无物理白名单表） | PASS（fail-closed，递归自引用未驱动访问器 SOE） | PASS |
| 10 | 正向守护：白名单 CTE `WITH recent AS (SELECT id FROM ai_session) SELECT * FROM recent` | PASS | PASS |

## 2. 确认的真实缺陷与修复

### F1. 结果脱敏只按输出列名（别名 label）匹配，敏感列可被 benign 别名绕过

- **现象（基线失败证据）**：
  - 红队测试 `SqlResultMaskingRedteamTest` 基线编译即失败：6 处 `cannot find symbol: method maskRows(List<Map<String,Object>>, Set<String>, Map<String,String>)`——
    生产 `SqlResultMasker` 仅存在两参 `maskRows(rows, maskedColumns)`，只按 Map 的 key（JDBC `getColumnLabel`，即别名）做归一化匹配。
  - 源码证据（修复前 `SqlResultMasker.maskRows`）：`maskedColumns.contains(normalize(column))`，其中 `column` 就是输出 label；
    当上游执行 `SELECT password AS nickname ...`，返回行的 key 为 `nickname`，既不在脱敏集合中，原值 `p@ssw0rd` 会原样渲染给 LLM。
  - 同型变体：`SELECT password AS id`（别名 `id` 看似普通列）、`SELECT t.password AS p`（别名 `p`）均会绕过。
- **生产位置**：
  - `backend/src/main/java/com/agent/platform/common/SqlResultMasker.java`
  - `backend/src/main/java/com/agent/platform/tool/AgentTools.java`（SQL 结果读取与脱敏调用处）
- **修复（最小改动、签名兼容）**：
  1. `SqlResultMasker` 新增三参重载 `maskRows(rows, maskedColumns, sourceColumnByLabel)`：敏感判定同时检查**输出 label** 与 **JDBC 源列名**（`ResultSetMetaData#getColumnName`）；
     原两参签名保留不变，内部以 `null` 源列名映射委托到新重载（既有调用方与既有测试零改动兼容）。
  2. `AgentTools.executeReadOnlySql` 由 `queryForList` 改为 `query(sql, ResultSetExtractor)`：按 `getColumnLabel` 作为输出 key、同时取 `getColumnName` 建立 `label -> 源列名` 映射，一并传入脱敏器。
  3. 输出展示列名（别名）原样保留，仅替换命中的敏感值；输入行/Map 不被改写。
- **兼容措施**：
  - 既有 `SqlResultMaskerTest` 全部原样保留并通过（label-only 契约不变）；
  - 既有公开构造器签名、`normalize` 静态方法未改；
  - 既有 `AgentToolsReadOnlyExecutionTest` / `AgentToolsSqlHardeningTest` 的 JDBC stub 由 `queryForList` 同步到 `query(..., ResultSetExtractor)`，行为断言（租户谓词注入、脱敏、计时器标签、慢查询计数、零 DB 交互、异常标签）全部原样保留。
- **已记录的边界（不做猜测性收紧）**：
  - 表达式列（如 `CONCAT(password)`、`UPPER(secret)`）在 MySQL Connector/J 元数据中不暴露源列名；该场景回退到 label 匹配。
    硬拒绝表（`sys_user` / `ai_model_provider`）已在 AST 护栏层拦截，不依赖结果脱敏兜底。
  - 真实 JDBC 元数据解析需连接数据库验证；本次以脱敏器源列名映射的单元契约测试为准，集成层留待联调环境覆盖。

## 3. 测试与统计

- 新增红队测试 16 个：
  - `SqlResultMaskingRedteamTest`（7）：benign 别名下敏感源列掩码、`id` 别名绕过、源列名归一化（下划线/大小写变体）、良性列保留、表达式列无崩溃、legacy label-only 行为、`null` 源映射回退。
  - `SqlGuardRedteamTest`（9）：四类行锁读、CTE 隐藏敏感表（validator + guard 两层）、链式 CTE、Unicode 字面量保留、引号外标记拦截、BOM 前置 fail-closed、5000 层括号无 SOE、递归 CTE 优雅拒绝、白名单 CTE 正向放行。
- 全量后端测试：**441 tests, Failures 0, Errors 0, Skipped 0**（`mvn-throttled.ps1` 全量 `test`，BUILD SUCCESS）。
- 关联既有测试全部回归通过：`SafeSqlValidatorTest`、`SafeSqlSecurityFixTest`、`SafeSqlRedteamTest`(redteam2)、`SqlGuardReproTest`(repro)、`SqlResultMaskerTest`、`SqlToolTableGuardTest`、`AgentToolsReadOnlyExecutionTest`、`AgentToolsSqlHardeningTest`、`MainGapFixTest`、`ReadOnlyGrantScriptTest`、`SqlToolPropertiesTest`、`SqlToolDataSource*` 等。

## 4. 变更文件清单

Commit 1（红队测试包）：
- `backend/src/test/java/com/agent/platform/redteamsql/SqlResultMaskingRedteamTest.java`
- `backend/src/test/java/com/agent/platform/redteamsql/SqlGuardRedteamTest.java`

Commit 2（生产最小修复 + 既有测试 stub 同步 + 本报告）：
- `backend/src/main/java/com/agent/platform/common/SqlResultMasker.java`
- `backend/src/main/java/com/agent/platform/tool/AgentTools.java`
- `backend/src/test/java/com/agent/platform/tool/AgentToolsReadOnlyExecutionTest.java`
- `backend/src/test/java/com/agent/platform/tool/AgentToolsSqlHardeningTest.java`
- `docs/redteam-sql-wave-c.md`
