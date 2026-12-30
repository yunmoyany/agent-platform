# Agent Checkpoint 状态机（长周期 HITL 审批持久化与安全恢复）

> 对应 README「演进路线（Next Horizon）」第 1 项：长周期 Agent Checkpoint 状态机。
> 源码：[`AgentCheckpointService.java`](../backend/src/main/java/com/agent/platform/service/AgentCheckpointService.java) ·
> 实体：[`AiAgentCheckpoint.java`](../backend/src/main/java/com/agent/platform/entity/AiAgentCheckpoint.java) ·
> Mapper：[`AgentCheckpointMapper.java`](../backend/src/main/java/com/agent/platform/mapper/AgentCheckpointMapper.java) ·
> Controller：[`AgentCheckpointController.java`](../backend/src/main/java/com/agent/platform/controller/AgentCheckpointController.java) ·
> 迁移脚本：[`V5__agent_checkpoint.sql`](../backend/src/main/resources/db/migration/V5__agent_checkpoint.sql) ·
> 测试：[`AgentCheckpointServiceTest.java`](../backend/src/test/java/com/agent/platform/service/AgentCheckpointServiceTest.java)、[`AgentCheckpointControllerTest.java`](../backend/src/test/java/com/agent/platform/controller/AgentCheckpointControllerTest.java)

---

## 1. 解决的问题

HITL 审批默认阻塞在原始 ReAct / SSE 线程上，等待 120 秒超时即放弃。但真实场景中审批可能跨小时、跨夜晚，甚至中间发生进程重启、SSE 线程断开：

- 原线程已经结束，批准后无人恢复执行；
- 重复点击 / 多节点重复广播可能导致同一高危工具被执行多次；
- 超时、拒绝、恢复失败等状态需要可追溯、可在会话中回放。

Checkpoint 把「待审批 / 待恢复」的工具调用持久化到数据库，审批通过后由用户显式触发恢复，配合 **一次性 CAS 认领** 保证被批准的工具最多执行一次，且只允许恢复白名单内的纯只读内置工具。

## 2. 状态机

所有状态迁移只允许走显式 CAS 白名单边（`WHERE id=? AND state=?`，影响行数 `==1` 才算成功）：

```mermaid
stateDiagram-v2
    [*] --> WAITING_APPROVAL: createWaitingApproval
    WAITING_APPROVAL --> APPROVED_PENDING_RESUME: onApprovalResolved(approved=true)
    WAITING_APPROVAL --> REJECTED: onApprovalResolved(approved=false)
    WAITING_APPROVAL --> EXPIRED: sweep / expireIfStale (超 expire_at)
    APPROVED_PENDING_RESUME --> RESUMING: resumeApproved CAS 认领
    APPROVED_PENDING_RESUME --> EXPIRED: sweep / expireIfStale (超 expire_at)
    RESUMING --> RESUMED: 工具执行成功
    RESUMING --> RESUME_FAILED: 工具执行异常
    REJECTED --> [*]
    EXPIRED --> [*]
    RESUMED --> [*]
    RESUME_FAILED --> [*]
```

| 状态 | 含义 |
| :--- | :--- |
| `WAITING_APPROVAL` | 已落库，等待人工审批 |
| `APPROVED_PENDING_RESUME` | 审批通过，等待用户触发恢复执行 |
| `REJECTED` | 审批拒绝，终态 |
| `EXPIRED` | 超过 `expire_at` 仍未恢复，定时清扫兜底，终态 |
| `RESUMING` | 已被一次性 CAS 认领，正在执行恢复工具 |
| `RESUMED` | 恢复执行成功，终态（结果摘要写入 `result_text`） |
| `RESUME_FAILED` | 恢复执行失败，终态（`last_error` 截断 500 字符） |

### 与 HITL 审批单的关联

- `approval_id` 与 `ai_approval_request.id` 关联，**唯一索引**保证一张审批单最多对应一个 checkpoint；并发重复插入命中 `DuplicateKeyException` 时幂等返回已有记录。
- `onApprovalResolved(approvalId, approved, note)` 设计为**幂等**：重复 Pub/Sub 广播、重复点击不会抛冲突；已处于目标状态直接返回当前行；非法迁移只记 warn 不改状态。
- checkpoint 自身的 `expire_at` 默认 TTL 24 小时（可配 `app.checkpoint.ttl-hours`），覆盖「小时级跨天审批」场景，不再受 120 秒内存超时约束。

## 3. 安全性设计

- **一次性 CAS 认领防重复执行**：`APPROVED_PENDING_RESUME → RESUMING` 的更新带 `eq(state, APPROVED_PENDING_RESUME)` 条件；影响行数为 0 立即抛 `CONFLICT`，第二个并发 / 重复恢复请求被拒绝，**工具方法绝不会被调用第二次**。
- **只读工具白名单**：`RESUMABLE_TOOLS` 硬编码仅含无副作用的内置只读工具：`executeReadOnlySql`、`calculate`、`queryCityInfo`、`getWeather`、`webSearch`、`getCurrentTime`、`inspectAnalyticsTables`。写工具 / MCP 工具不进 checkpoint（`createWaitingApproval` 返回 `null`，由调用方按「不跟踪」处理）。
- **租户绑定与清理**：恢复执行期间 `ToolContextHolder.bind(userId)` 绑定当前租户（`executeReadOnlySql` 内部 AST 护栏依赖该身份做租户隔离），`finally` 中 `ToolContextHolder.clear()`，杜绝线程池复用串租户。
- **归属隔离**：所有查询按 `user_id + checkpoint_key` 定位；他人 / 不存在记录抛 `NOT_FOUND`，不泄露存在性。
- **失败不静默重试**：工具异常落 `RESUME_FAILED` 并记录截断错误，不自动重跑；前端可据此展示失败原因，避免二次 HITL 死循环。
- **参数快照边界**：`params_json` 只存工具入参（如 `{"sql": "..."}`），不存 API Key 等敏感配置；结果摘要截断 4000 字符，错误信息截断 500 字符，原始堆栈只进服务端日志。
- **定时清扫有界**：`@Scheduled` 每 5 分钟（`app.checkpoint.sweep-interval-ms`）扫描一批（`app.checkpoint.sweep-batch-size`，默认 200）超期的 `WAITING_APPROVAL / APPROVED_PENDING_RESUME` 记录 CAS 为 `EXPIRED`，避免全表大更新。

## 4. 数据表（V5 迁移）

`ai_agent_checkpoint`：

| 列 | 说明 |
| :--- | :--- |
| `id` | BIGINT 自增主键 |
| `checkpoint_key` | 公开恢复键（`chk_` + 24 位 UUID 短串），唯一 |
| `user_id` | 归属租户 |
| `session_id` | 可空，恢复结果回写会话用 |
| `approval_id` | 关联 HITL 审批单，唯一索引（可空，多 NULL 不冲突） |
| `tool_name` | 白名单内工具名 |
| `params_json` | 工具入参快照（TEXT） |
| `state` | 上述状态机常量 |
| `result_text` | 恢复结果摘要（截断 4000） |
| `decision_note` / `last_error` | 审批备注 / 最近错误（截断 500） |
| `created_at` / `updated_at` | DATETIME，默认当前时间 / 自动更新 |
| `expire_at` | 过期时间，NOT NULL |

索引：`(user_id, state, id)` 列表查询、`uk_chk_approval(approval_id)` 唯一、`idx_chk_expire(expire_at)` 清扫。

## 5. 公开 API

### 内部 Service 方法

| 方法 | 说明 |
| :--- | :--- |
| `createWaitingApproval(userId, sessionId, approvalId, toolName, paramsJson, ttl)` | 落库待审批 checkpoint；非白名单工具返回 `null`；同 `approval_id` 幂等返回已有记录 |
| `onApprovalResolved(approvalId, approved, note)` | 审批决议回调，CAS 推进状态，幂等 |
| `expireIfStale(approvalId)` | 单条超时收尾 CAS 到 `EXPIRED` |
| `sweepExpired()` | `@Scheduled` 批量超时清扫 |
| `resumeApproved(userId, checkpointKey)` | 核心恢复：归属校验 → 过期/状态校验 → CAS 认领 → 执行白名单工具 → `RESUMED` / `RESUME_FAILED`，返回 `{state, result}` |
| `listMine(userId, state, limit)` | 当前用户列表，id desc，limit 钳制 1..100 |
| `getMine(userId, checkpointKey)` | 单条归属查询 |

### HTTP 接口（`/api/checkpoints`，默认 JWT 认证链保护，无需改 SecurityConfig）

| 方法 | 路径 | 说明 |
| :--- | :--- | :--- |
| GET | `/api/checkpoints?state=&limit=` | 当前用户 checkpoint 列表；`state` 可选过滤，`limit` 钳制 1..100 |
| GET | `/api/checkpoints/{checkpointKey}` | 单条详情（归属校验） |
| POST | `/api/checkpoints/{checkpointKey}/resume` | 触发恢复；返回 `{state, result}`；重复恢复返回 409 |

响应结构沿用全局 `Result<T>`：`code / message / data / traceId / timestamp`。

## 6. 主协调接入 `HitlApprovalService` 钩子建议

> 本特性分支不修改 `HitlApprovalService.java`，以下 4 处钩子由主协调合并时接入。注入 `AgentCheckpointService` 后：

**① 创建审批单后落 checkpoint**（`HitlApprovalService.createPending`，`approvalMapper.insert(row)` 成功、`return id` 之前，约第 71-76 行）：

```java
// 在 approvalMapper.insert(row) 成功之后：
agentCheckpointService.createWaitingApproval(userId, sessionId, id, toolName, toolParams, null);
// 非白名单工具内部返回 null，不影响审批主流程
```

**② 审批决议 CAS 成功后同步 checkpoint**（`HitlApprovalService.decide`，第 144-146 行 `updated == 0` 校验通过之后）：

```java
// CAS 成功、row.setStatus(...) 之后：
agentCheckpointService.onApprovalResolved(approvalId, approved, cleanNote);
```

**③ 审批超时收尾后同步 EXPIRED**（`HitlApprovalService.markTimedOut`，第 242-248 行更新语句之后）：

```java
agentCheckpointService.expireIfStale(approvalId);
```

**④ 取消 / 中止分支**（`cancelPending` 调用 `markTimedOut` 处，随 ③ 一并覆盖即可）。

### 前端轮询 / 展示建议

- 进入会话或刷新后调用 `GET /api/checkpoints?state=APPROVED_PENDING_RESUME` 拉取「待恢复」列表；
- 卡片展示 `toolName`、`decisionNote`、`expireAt`，点击「恢复执行」调 `POST /api/checkpoints/{key}/resume`；
- `RESUMED` 展示 `resultText`；`RESUME_FAILED` 展示 `lastError` 友好提示；`REJECTED / EXPIRED` 置灰不可恢复；
- 也可在 `approval_resolved` SSE 事件后刷新一次列表，无需长轮询。

### 恢复结果回写会话历史（闭环）

恢复成功后，工具结果不能只停留在恢复中心弹窗：`resumeApproved` 在一次性 CAS 把状态推进到 `RESUMED`（影响行数 `==1`）之后，会把结果摘要作为一条 `assistant` 消息回写来源会话，使后续对话上下文与消息列表都能看到本次恢复产出。

- **写入路径**：复用 `HistoryService.appendAssistantMessage(userId, sessionId, content, …)`，归属校验（NOT_FOUND / FORBIDDEN）、消息计数与历史缓存失效（`evictCache`）均由该方法完成，不另开写库通道。
- **消息格式**：`[恢复执行 <toolName> (checkpoint: <checkpointKey> cp-<24hex>)]` + 工具结果摘要（摘要截断 4000 字符），文本明确标识来源与 checkpoint 键，便于追溯与幂等识别。
- **幂等**：写库前按 `session_id + user_id + role='assistant'` + 消息内容中的 `cp-<24hex>` 标记做存在性预检；已存在则跳过。配合 `APPROVED_PENDING_RESUME → RESUMING` 的一次性 CAS 认领，重复恢复 / 并发重放不会写入第二条相同结果；预检读取失败时 fail-open（不屏蔽结果），工具本身仍受 CAS 至多执行一次约束。
- **非阻断**：回写会话消息的任何异常只记 `warn`，不回滚已 `RESUMED` 的恢复，也不向调用方抛 500；工具执行失败落 `RESUME_FAILED` 时不写会话消息。

## 7. 配置项（均带默认值，无需改 `application.yml`）

| 键 | 默认 | 说明 |
| :--- | :--- | :--- |
| `app.checkpoint.enabled` | `true` | 定时清扫总开关 |
| `app.checkpoint.ttl-hours` | `24` | checkpoint 默认 TTL（小时） |
| `app.checkpoint.sweep-batch-size` | `200` | 单次清扫批量上限 |
| `app.checkpoint.sweep-interval-ms` | `300000` | 清扫间隔（毫秒） |

## 8. 测试覆盖

纯内存 + Mockito，不连真实 MySQL / Redis / DashScope：

- 正常流转 `WAITING_APPROVAL → APPROVED_PENDING_RESUME → RESUMING → RESUMED`，只读工具仅执行一次，结果回写会话；
- 拒绝路径 → `REJECTED`，不再恢复且工具不被调用；
- 过期后 resume 抛 `CONFLICT`；
- `onApprovalResolved` 重复调用幂等；
- 并发 / 重复 resume：CAS 首次 1、再次 0，第二次抛 `CONFLICT` 且工具 `times(1)`；
- 他人 checkpoint 查询 / 恢复抛 `NOT_FOUND`，工具不被调用；
- 恢复执行期间 `ToolContextHolder` 绑定 userId，执行后 finally 清除；
- 工具异常落 `RESUME_FAILED`，错误信息截断持久化；
- 非白名单工具不跟踪；批量清扫两条超期记录；列表 limit 钳制到 100；缺失审批决议为 no-op；
- Controller 层：列表 / 详情 / 恢复响应结构、409 冲突、404 不存在映射。
- 会话闭环：成功恢复回写一条带来源标记的会话消息；已存在标记不重复写；跨用户恢复在写入前拒绝；回写异常不影响 `RESUMED` 返回；工具失败不落会话消息；旧构造器（无消息 Mapper）不抛 NPE。

