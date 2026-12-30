# 第二轮安全红队对抗测试报告（Wave B / redteam2）

- 分支：`test/redteam2`（基线 `dad9549`，含热修 `fcde68a8`）
- 测试包：`backend/src/test/java/com/agent/platform/redteam2/`（独立新增，未修改任何既有测试或放宽既有断言）
- 范围：Checkpoint REST API 与恢复安全、语义缓存串桶与失效残留、只读 SQL 数据源边界
- 约束：未连接真实 MySQL/Redis/Qdrant/Docker；未 push；未执行 `git gc`。

## 1. 攻击向量与结果总览

| # | 攻击向量 | 基线结果 | 修复后 |
|---|---------|---------|--------|
| 1 | 跨用户越权读取 checkpoint（`GET /{key}`，他人 `paramsJson/resultText` 泄露） | **未拦截**（见 F1） | PASS（404 NOT_FOUND） |
| 2 | 跨用户越权恢复执行（`POST /{key}/resume`，他人工具被触发） | **未按属主拒绝**（见 F2） | PASS（404 NOT_FOUND，不调用工具 bean） |
| 3 | 非白名单工具落库为 `APPROVED_PENDING_RESUME` 后被恢复 | **CAS 前缺预检**（见 F3） | PASS（400 BAD_REQUEST，不占 RESUMING、不绑租户上下文） |
| 4 | 重放 / 并发 CAS：同一已批准 checkpoint 重复恢复、双线程竞争 | PASS（第二次 409，工具至多执行 1 次） | PASS |
| 5 | 状态参数注入 / 超长值：`state=DROP TABLE ...`、5000 字符 | PASS（参数化绑定，不拼接 SQL，不抛 500） | PASS |
| 6 | 缓存跨用户串桶（相同 query/kbIds/mode） | PASS（miss） | PASS |
| 7 | 缓存 ALL / 具体 KB / 子集 `[1]` / 超集 `[1,2]` 串桶 | PASS（互不命中；乱序归一到同一桶） | PASS |
| 8 | 写入新文档后旧缓存残留：`invalidateKb` 是否同时清 ALL 桶与多 KB 联合桶 | PASS（ALL、`[1]`、`[1,2]` 均被清，`[2]` 保留；不影响其他租户） | PASS |
| 9 | CTE 前缀写：`WITH x AS (SELECT 1) DELETE/UPDATE ...` | PASS（非 SELECT AST 被拦截） | PASS |
| 10 | CTE 内嵌写：`WITH leaked AS (DELETE ... RETURNING id) SELECT ...` | **ClassCastException 逃逸**（见 F4） | PASS（400 安全拒绝） |
| 11 | 替代加锁读：`FOR SHARE`、`FOR UPDATE SKIP LOCKED`、`LOCK IN SHARE MODE` | PASS | PASS |
| 12 | 表白名单绕过：反引号 `` `sys_user` ``、大小写混淆 `SYS_USER`、schema 前缀 `agent_platform.sys_user`、反引号 schema 限定 | PASS | PASS |
| 13 | 注释变体：`/*!50100 */`、`#`、`--`、块注释 | PASS | PASS |
| 14 | CTE 别名冒充白名单表名（无物理表） | PASS | PASS |
| 15 | CTE 后堆叠语句 `; DELETE ...` | PASS | PASS |

## 2. 确认的真实缺陷与修复

### F1. `getMine` 取到行后缺二次属主校验（纵深防御缺口）

- **现象（基线失败证据）**：`CheckpointRedteamTest.crossUserGetMineMustNotLeakParamsJsonOrResultText` ——
  `Expected com.agent.platform.common.BusinessException to be thrown, but nothing was thrown.`
  Service 层仅凭 MyBatis-Plus wrapper 上的 `.eq(userId)` 过滤，取到行后未再断言 `row.userId` 与当前用户一致；一旦 mapper 侧返回他人行，`paramsJson/resultText` 会随响应泄露。
- **生产位置**：`backend/src/main/java/com/agent/platform/service/AgentCheckpointService.java#getMine`
- **修复**：取到行后追加属主二次校验，不匹配抛 `NOT_FOUND`（对外不区分"不存在"与"无权访问"，避免枚举）。

### F2. `resumeApproved` 缺二次属主校验，越权恢复未按 404 拒绝

- **现象（基线失败证据）**：`CheckpointRedteamTest.crossUserResumeMustNotExecuteVictimTool` ——
  `expected: <NOT_FOUND> but was: <CONFLICT>`。属主校验缺失，状态门先跑，返回了冲突而非 404；Mock 场景下未触发工具 bean。
- **生产位置**：`AgentCheckpointService.java#resumeApproved`
- **修复**：取到行后与 F1 同样的属主二次校验，不匹配抛 `NOT_FOUND`，在任何 CAS / 工具调用之前拦截。

### F3. 非白名单工具在 CAS 占用 RESUMING 之后才被 switch 默认分支拒绝

- **现象（基线失败证据）**：`CheckpointRedteamTest.nonWhitelistedToolRowIsRejectedWithoutTouchingToolBean` ——
  `expected: <BAD_REQUEST> but was: <CONFLICT>`。当前流程先把行 CAS claim 到 `RESUMING`，再在 `invokeResumableTool` default 分支抛错；工具 bean 不会被调用（switch default 先抛），但会先占用恢复状态槽位。
- **生产位置**：`AgentCheckpointService.java#resumeApproved`
- **修复**：CAS 之前增加白名单预检（`RESUMABLE_TOOLS`），非白名单工具直接 `BAD_REQUEST`；不 claim `RESUMING`、不绑定 `ToolContextHolder`。

### F4. CTE 内嵌非 SELECT 语句导致 JSqlParser `ClassCastException` 逃逸

- **现象（基线失败证据）**：`SafeSqlRedteamTest.cteEmbeddingWriteOperationIsRejected` ——
  `must reject: WITH leaked AS (DELETE FROM demo_city RETURNING id) SELECT * FROM leaked ==> Unexpected exception type thrown, expected: <java.lang.IllegalArgumentException> but was: <java.lang.ClassCastException>`。
  堆栈：`WithItem.getSelect()` 把 `ParenthesedDelete` 强转 `ParenthesedSelect`，在 `TablesNamesFinder.visit(WithItem)` 内崩溃。校验器契约是把非只读 SQL 统一转成 `IllegalArgumentException` 安全拒绝，内部类型转换异常逃逸属于防护边界缺陷（工具层 `catch Exception` 虽未让语句落到 JDBC，但错误类型脱离了脱敏契约）。
- **生产位置**：`backend/src/main/java/com/agent/platform/common/SafeSqlValidator.java`（CTE 收集循环）
- **修复**：在 AST 遍历 visitor 之前，逐个检查 `WithItem.getParenthesedStatement()` 必须是 `ParenthesedSelect`，否则抛 `IllegalArgumentException("WITH 子句仅允许包含只读 SELECT 查询语句")`，消除强转崩溃路径。

## 3. 生产文件改动清单

| 文件 | 改动 |
|------|------|
| `backend/src/main/java/com/agent/platform/common/SafeSqlValidator.java` | 新增 `ParenthesedSelect` 导入；WITH 子句体类型预检（+7 行） |
| `backend/src/main/java/com/agent/platform/service/AgentCheckpointService.java` | `getMine` / `resumeApproved` 取行后二次属主校验；`resumeApproved` CAS 前白名单预检（+10 / -2 行）。未改动构造器签名与既有公开方法签名 |

未改动：`KnowledgeBaseService` 构造器与缓存接线、`SafeUrlValidator`、`GlobalExceptionHandler` 白名单脱敏逻辑、任何既有测试文件。

## 4. 测试统计

- 红队新增包 `redteam2`：**25 个用例，0 失败，0 错误**
  - `CheckpointRedteamTest` 8
  - `SafeSqlRedteamTest` 11
  - `SemanticCacheRedteamTest` 6
- 受影响既有测试（`SafeSql*`、`SqlToolDataSourceConfigTest`、`AgentCheckpoint*`、`KnowledgeBaseSemanticCacheWiringTest`、`SqlGuardReproTest`、`SqlToolDatasourceEdgeReproTest`）：**57 个用例，0 失败，0 错误**
- 后端全量 `mvn test`：**347 个用例，0 失败，0 错误，0 跳过**（BUILD SUCCESS）

## 5. 备注

- 语义缓存链路（跨用户隔离、ALL/具体 KB/子集/超集桶分离、`invalidateKb` 同时失效 ALL 桶与含该 KB 的多 KB 联合桶、按租户隔离）在基线即通过，未发现缓存脏数据残留 Bug。
- Checkpoint 列表 `GET /api/checkpoints` 查询条件始终携带 `user_id` 等值过滤；`state` 入参经 MyBatis-Plus 参数化绑定，无 SQL 拼接风险，注入式 / 超长值用例均被安全消化。
