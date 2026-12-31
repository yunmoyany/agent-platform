# 长流自动断点续传（跨进程流式恢复）技术设计方案

> 对应 README「演进路线（Next Horizon）」第 2 项与 `研发路线规划.md:165` 第 5 项（长流自动断点续传，未开始），
> 在既有 `docs/agent-checkpoint.md` 的 7 态 HITL Checkpoint 状态机之上补齐「流式输出断点续传」能力。
> 本文为设计文档，不含代码改动；所有类名、方法名、字段名、行号均以当前主干代码为准。

## 目录

- [1. 目标、支持场景与非目标](#1-目标支持场景与非目标)
- [2. 现状盘点：可复用能力与缺口](#2-现状盘点可复用能力与缺口)
- [3. 推荐方案设计](#3-推荐方案设计)
  - [3.1 总体架构：双控制面 + 追加事件日志](#31-总体架构双控制面--追加事件日志)
  - [3.2 持久化事件日志与 V6 迁移](#32-持久化事件日志与-v6-迁移)
  - [3.3 恢复入口与 SSE 协议契约](#33-恢复入口与-sse-协议契约)
  - [3.4 进程重启、租约 CAS 与并发防冲突](#34-进程重启租约-cas-与并发防冲突)
  - [3.5 LLM 调用断点续传的现实约束与降级](#35-llm-调用断点续传的现实约束与降级)
  - [3.6 与 HITL 7 态及现有钩子的衔接](#36-与-hitl-7-态及现有钩子的衔接)
  - [3.7 安全设计](#37-安全设计)
  - [3.8 前端交互与 API 契约变更](#38-前端交互与-api-契约变更)
  - [3.9 备选方案与权衡](#39-备选方案与权衡)
- [4. 分阶段落地计划](#4-分阶段落地计划)
- [5. 测试策略与可复用基建](#5-测试策略与可复用基建)
- [6. 现有架构约束与风险](#6-现有架构约束与风险)

---

## 1. 目标、支持场景与非目标

### 1.1 支持场景（按保真度从高到低）

| 编号 | 场景 | 恢复保真度 | 依赖条件 |
| :--- | :--- | :--- | :--- |
| S1 | 模型长回答中途客户端断连 / 刷新页面 / 网络抖动后重连 | **精确 token 级续流**：只补发 `seq > lastSeq` 的缺失片段，不重复调用 LLM | 原后端 JVM 与上游 `Flux<ChatResponse>` 仍在断连宽限期内存活 |
| S2 | 后端进程重启 / Pod 漂移，长回答已生成部分片段 | **前缀续写**：已生成片段可完整回放，随后将前缀注入上下文继续生成 | 中断点位于 token 阶段且无未完成的工具调用 |
| S3 | 工具链中段暂停 / 恢复（含跨进程） | **精确重放白名单只读工具**后继续模型流 | 待执行工具在 `AgentCheckpointService.RESUMABLE_TOOLS` 内且有参数快照 |
| S4 | HITL 审批通过后恢复流式输出 | **审批恢复 + 续流**：沿用现有一次性 CAS 认领，工具结果回注后续流 | 审批单状态 `APPROVED`，关联 `ai_agent_checkpoint` 未终态 |

### 1.2 非目标

- **不做 token 级 LLM 服务端续生成**：OpenAI 兼容 `/v1/chat/completions`（`DynamicChatModelFactory.createChatClient`）无中途 token offset 续传协议，S2 为语义续写而非字节级续写。
- **不做跨节点分布式强一致与跨节点实时上游流接管**：S1 仅在持有上游订阅的原 JVM 内有效；多实例间通过 DB 租约与事件日志协调，不共享内存 `Sinks.Many`。
- **不自动重放写工具 / MCP 工具 / 沙箱工具 / 非白名单 HITL 工具**：与 `AgentCheckpointService.RESUMABLE_TOOLS` 策略保持一致，不可恢复点明确降级。
- **不做无限期保留**：事件日志跟随 checkpoint TTL（默认 24h）清理；`ai_message` 与 `ai_tool_log` 仍承担最终审计职责。

---

## 2. 现状盘点：可复用能力与缺口

### 2.1 可直接复用

| 资产 | 位置 | 复用方式 |
| :--- | :--- | :--- |
| 7 态 HITL Checkpoint 表与状态机 | `backend/src/main/resources/db/migration/V5__agent_checkpoint.sql:7-25`；`service/AgentCheckpointService.java:49-55,135-444` | `ai_agent_checkpoint` 保留为 HITL 工具审批控制面；`createWaitingApproval` / `onApprovalResolved` / `expireIfStale` / `resumeApproved` / `claimLiveExecution` / `sweepExpired` 原样复用 |
| 一次性 CAS 认领与防重复执行 | `AgentCheckpointService.java:372-410`（`APPROVED_PENDING_RESUME → RESUMING`）、`claimLiveExecution:267-299` | 流式控制面沿用「CAS + 影响行数 == 1」范式 |
| 只读工具白名单与租户绑定 | `AgentCheckpointService.java:78-80,489-501`；`tool/ToolContextHolder.java` | 工具段续传直接复用 `invokeResumableTool` 与 `ToolContextHolder.bind/clear` |
| HITL 钩子与 Pub/Sub 对账 | `service/HitlApprovalService.java:69-98,154-197,202-218,296-334,370-377` | 审批决议与超时同步链路已完整，补齐「审批通过后继续流式输出」的衔接 |
| SSE 事件契约 | `service/ChatService.java:165,205,222,250`；`tool/ObservableToolCallback.java:71,87,102,140`；`tool/ToolExecutionContext.java:57-68` | 现有事件名：`meta` / `token` / `tool_start` / `tool_end` / `citation` / `approval_required` / `approval_resolved` / `done` / `error` |
| 会话归属与历史缓存 | `service/HistoryService.java:86-93,134-190,199-244,345-350` | 归属校验、`appendAssistantMessage`、`buildHistory` 与 Redis epoch 防脏写缓存 |
| 定时清扫开关 | `config/CheckpointScheduleConfig.java:11-12`（`@EnableScheduling`） | 复用调度能力新增流式租约/事件清理任务 |
| 鉴权与限流 | `security/SecurityConfig.java:59-68`（`anyRequest().authenticated()`）；`common/RateLimitFilter.java:204-220` | 新端点落在 `/api/chat/**` 即自动纳入 `chat` 限流档（30/min） |
| 前端恢复中心与 SSE 解析器 | `frontend/src/views/checkpoint/CheckpointsView.vue:204-268`；`frontend/src/utils/sseParser.js:24-59,67-131`；`frontend/src/utils/checkpointMeta.js:8-62`；`frontend/src/views/chat/ChatView.vue:450-512,514-627` | 扩展列表/状态标签与 `dispatchStreamEvent` 去重，不另起页面 |

### 2.2 关键缺口

1. **断连即销毁上游**：`ChatService.java:256-275` 的 `doOnCancel` 立即 `cancelPendingApproval(ctx)` 并 `upstream.dispose()`，同时把半截文本落 `ai_message`；客户端重连无流可接。
2. **无增量事件持久化**：`meta`/`token`/`tool_*`/`citation` 仅经 `ToolExecutionContext.emit` 推入 unicast `Sinks.Many`，进程重启即丢失；`ai_message` 每轮只落一条最终文本（`HistoryService.appendAssistantMessage:163-190`）。
3. **无 seq / offset、无幂等重放**：`ServerSentEvent` 未设置 `id`，前端 `sseParser.js:24-59` 只解析 `event`/`data`，无法按 offset 去重。
4. **无跨进程租约**：`SessionTurnLockRegistry:14-41` 是 JVM 内 `ConcurrentHashMap.newKeySet()`，`tryAcquire` 仅防同实例重入，重启后自动失效，无法阻止多实例并发恢复。
5. **无恢复入口**：`ChatController.java:27-30` 只有 `POST /api/chat/stream`；`AgentCheckpointController.java:41-44` 的 `POST /api/checkpoints/{key}/resume` 只同步执行一个白名单工具并返回 `{state, result}`，不产出 SSE。
6. **无区分「手动停止」与「网络断连」**：`ChatView.vue:432-442` 的 `stopStream()` 与网络异常都走同一个 `AbortController.abort()`，后端无法判断该释放还是该保留上游。

---

## 3. 推荐方案设计

### 3.1 总体架构：双控制面 + 追加事件日志

- **控制面 A（既有）**：`ai_agent_checkpoint` 负责 HITL 工具审批的 7 态机；`POST /api/checkpoints/{key}/resume` 语义保持向后兼容。
- **控制面 B（新增）**：`ai_checkpoint_stream` 负责长流的生命周期、`seq` 水位、租约与续写模式；`checkpoint_key` 同样使用 `chk_` + 24 位 UUID 短串，与 A 表全局不冲突（列独立，避免改动 V5 导致 `FlywayCheckpointSchemaSmokeTest.checkpointTableColumnsAndIndexesMatchDdl` 失败）。
- **数据面（新增）**：`ai_checkpoint_event` 追加写 SSE 事件日志，以 `(checkpoint_key, seq)` 唯一键保证顺序与幂等；Redis Stream 仅作可选热尾随提示，不作为事实来源。

核心原则：**事件先落库、后推 SSE**；`seq` 由控制面行上的原子更新分配；客户端始终以 `lastSeq` 为水位，服务端保证「回放 + 尾随」不重不漏。

### 3.2 持久化事件日志与 V6 迁移

新增 `backend/src/main/resources/db/migration/V6__checkpoint_stream_event.sql`（衔接 V5，版本号满足 `MigrationVersionOrderTest` 连续递增约束；**不修改 V1–V5**）：

```sql
CREATE TABLE IF NOT EXISTS ai_checkpoint_stream (
    id                 BIGINT AUTO_INCREMENT PRIMARY KEY,
    checkpoint_key     VARCHAR(64)  NOT NULL COMMENT 'chk_ + 24-hex, 与 ai_agent_checkpoint 同前缀',
    user_id            BIGINT       NOT NULL,
    session_id         BIGINT       DEFAULT NULL,
    agent_id           BIGINT       DEFAULT NULL,
    trace_id           VARCHAR(64)  DEFAULT NULL,
    state              VARCHAR(32)  NOT NULL DEFAULT 'STREAMING'
                       COMMENT 'STREAMING/SUSPENDED/RESUMING/RESUMED/RESUME_FAILED/AUTO_EXPIRED',
    last_seq           INT          NOT NULL DEFAULT 0,
    lease_owner        VARCHAR(128) DEFAULT NULL COMMENT 'instanceId: 持有上游或续写权的节点',
    lease_until        DATETIME     DEFAULT NULL,
    resume_token       VARCHAR(64)  DEFAULT NULL COMMENT '幂等续传令牌',
    resume_mode        VARCHAR(32)  DEFAULT NULL COMMENT 'LIVE_RECONNECT/PREFIX_CONTINUE/TOOL_REPLAY',
    user_message_id    BIGINT       DEFAULT NULL,
    assistant_message_id BIGINT     DEFAULT NULL,
    pending_approval_id  VARCHAR(64) DEFAULT NULL COMMENT '关联的 ai_approval_request.id',
    pending_checkpoint_key VARCHAR(64) DEFAULT NULL COMMENT '关联的 ai_agent_checkpoint.checkpoint_key',
    pending_call_id    VARCHAR(32)  DEFAULT NULL COMMENT '用于重放 tool_end 时对齐 callId',
    last_error         VARCHAR(500) DEFAULT NULL,
    created_at         DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at         DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    expire_at          DATETIME     NOT NULL,
    UNIQUE KEY uk_cs_key (checkpoint_key),
    KEY idx_cs_user_state (user_id, state, id),
    KEY idx_cs_user_session (user_id, session_id, id),
    KEY idx_cs_lease (lease_until),
    KEY idx_cs_expire (expire_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT '长流断点续传控制面与租约';

CREATE TABLE IF NOT EXISTS ai_checkpoint_event (
    id            BIGINT AUTO_INCREMENT PRIMARY KEY,
    checkpoint_key VARCHAR(64)  NOT NULL,
    user_id       BIGINT       NOT NULL,
    session_id    BIGINT       DEFAULT NULL,
    seq           INT          NOT NULL COMMENT '单 checkpoint 内单调递增，从 1 开始',
    event         VARCHAR(32)  NOT NULL COMMENT '与 SSE event 名一致',
    payload_json  MEDIUMTEXT   NOT NULL COMMENT 'SSE 事件 data 的 JSON 序列化（脱敏后）',
    created_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_cpe_key_seq (checkpoint_key, seq),
    KEY idx_cpe_user_key (user_id, checkpoint_key, seq),
    KEY idx_cpe_created (created_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT 'SSE 增量事件追加日志（断点回放源）';
```

**写入策略**（新增 `service/CheckpointStreamService`）：
- `openStream(userId, sessionId, agentId, traceId, userMessageId)`：插入 `STREAMING` 行并 `lease_owner=nodeId`、`lease_until=now+leaseTtl`；在 `meta` 事件中携带 `checkpointKey`。
- `appendEvents(checkpointKey, nodeId, List<EventDraft>)`：**批量**写，`seq` 通过控制行 CAS 自增（先 `UPDATE ai_checkpoint_stream SET last_seq=last_seq+? WHERE checkpoint_key=? AND lease_owner=? AND state IN ('STREAMING','RESUMING')` 再按连续区间插入事件，单事务内完成）。`token` 片段按 100–200 ms 或 16–32 字符合并；`meta`/`tool_*`/`citation`/`approval_*`/`done`/`error` 事件立即落库。单事件 payload 上限 8 KB、单 checkpoint 上限 20000 事件 / 2 MB，超限触发 `RESUME_FAILED` 而不是撑爆库。
- **保留/清理**：`expire_at` 默认 `now + app.checkpoint.ttl-hours`（复用默认 24h）；`@Scheduled` 复用 `CheckpointScheduleConfig`，按 `sweep-batch-size`（默认 200）分批 `DELETE ... WHERE checkpoint_key IN (SELECT ... expire_at < now)` 清理事件与控制行；已 `RESUMED` 的行保留至 `expire_at` 供重连回放 `done`。

**为何不扩展 `ai_message`**：`ai_message` 是「每轮一条完整 assistant 消息」语义，`HistoryService.appendAssistantMessage:186-188` 会 `incrementMessageCount` 并 `bumpEpoch`/`evictCache`，`buildHistory:269-290` 对单条消息截断 2000 字符、`listMessages:121-131` 限制 500 条；若逐 token 写入会污染消息计数、上下文缓存和历史窗口，且缺少事件类型/seq 维度。

### 3.3 恢复入口与 SSE 协议契约

**新增端点**（`ChatController.java` 增加 `@GetMapping`，沿用 `Flux.defer` 包装以把异常转成 SSE `error` 事件）：

| 方法 | 路径 | 说明 |
| :--- | :--- | :--- |
| GET | `/api/chat/stream?resumeCheckpointKey=&lastSeq=` | 流式续传主入口；`lastSeq` 缺省 0；`produces=TEXT_EVENT_STREAM_VALUE` |
| GET | `/api/checkpoints/{checkpointKey}/events?afterSeq=&limit=` | 事件分页查询（limit 钳制 1..500），供断线后展示已生成片段与兜底恢复 |
| POST | `/api/chat/stop` | 显式停止生成（与断连区分），请求体 `{checkpointKey}` |

**响应事件序列**（保持既有事件名不变，仅新增 `resume` 事件与标准 SSE `id:` 字段）：

1. `meta`：`{sessionId, agentId, agentName, model, provider, traceId, checkpointKey, resumed: true, replayFromSeq}`；
2. `resume`：`{checkpointKey, mode, lastSeq}`（`mode` ∈ `LIVE_RECONNECT` / `PREFIX_CONTINUE` / `TOOL_REPLAY`）；
3. 回放 `ai_checkpoint_event` 中 `seq > lastSeq` 的事件，每条设置 `ServerSentEvent.builder().id(String.valueOf(seq))`；
4. 若控制行仍 `STREAMING` 且 `lease_owner` 是存活节点：原子切换到该节点的 live `Sinks.Many` 尾随（订阅期间用服务端 `lastSentSeq` 与客户端 `lastSeq` 双重去重，回放与尾随交界处以 `seq` 裁剪）；
5. 若控制行 `SUSPENDED`：执行 §3.5 的续写/重放或降级；
6. **唯一终态**：仅当控制行 CAS 到 `RESUMED` 时才写一条 `done` 事件（含 `sessionId`/`messageId`/token/latency），`RESUME_FAILED` 写 `error`（新增 `code=4091`，`message` 经 `ErrorTextSanitizer.scrubSensitive` 处理）。重连时若 `done` 已在事件表，`seq > lastSeq` 自然只补发 `done`，满足 `SseEventSequenceTest` 的「恰好一个 `done`」不变量。

**与锁/CAS 协同**：`SessionTurnLockRegistry.tryAcquire` 仍用于同 JVM 内新对话重入保护（4090）；跨进程冲突由 §3.4 的 DB 租约接管。恢复请求必须先通过 `tryAcquire`/租约，再进入事件回放，避免与在线旧请求同时写 `ai_message`。断连宽限期内 `doFinally` **不释放** turn lock、不 dispose 上游（由宽限期到期任务或显式 `/api/chat/stop` 释放），从而让 S1 成立。

### 3.4 进程重启、租约 CAS 与并发防冲突

- `nodeId`：`spring.application.name` + 启动生成的 instance UUID（JVM 内唯一，配置在 `CheckpointStreamService`）。
- **认领 CAS**（`resumeStream`）：
  ```sql
  UPDATE ai_checkpoint_stream
     SET state='RESUMING', lease_owner=:nodeId, lease_until=:now+:leaseTtl, resume_token=:token
   WHERE checkpoint_key=:key AND user_id=:userId
     AND state IN ('STREAMING','SUSPENDED')
     AND (lease_owner IS NULL OR lease_until < :now)
  ```
  影响行数 `== 1` 才继续；0 行返回 SSE `error` 4092（正在由其他节点恢复），客户端退避重试。若请求带与当前行相同的 `resume_token`，则视为同一恢复尝试的幂等重连，直接走回放+尾随。
- **心跳**：流活跃期间每 `leaseTtl/3`（如 TTL 60s、心跳 20s）按 `WHERE checkpoint_key=? AND lease_owner=? AND state='RESUMING'` 续租；`doFinally` 仅释放自己持有的租约（`lease_owner = nodeId`），绝不释放他人租约。
- **清扫**（复用 `CheckpointScheduleConfig` 与 `app.checkpoint.sweep-interval-ms`）：
  - `RESUMING` 且 `lease_until < now` → CAS 回 `SUSPENDED`（尚未产生终态，允许重新认领续写）；
  - `STREAMING` 且 `lease_until < now` 且上游已不可达 → `SUSPENDED`；
  - 超过 `expire_at` 的非终态 → `AUTO_EXPIRED`；
  - 已 `RESUMED` / `RESUME_FAILED` 为终态，永不重新认领。
- **启动策略**：采用**按需懒恢复**而非启动全表扫描——用户在 `/checkpoints` 看到 `SUSPENDED` 或对话页自动重连时触发 `GET /api/chat/stream?resumeCheckpointKey=`；仅在 `@Scheduled` 中做租约过期与 TTL 清扫。这样避免多实例同时启动互相抢恢复。

### 3.5 LLM 调用断点续传的现实约束与降级

| 中断位置 | 恢复模式 | 具体策略 |
| :--- | :--- | :--- |
| 上游 `Flux<ChatResponse>` 仍存活（S1） | `LIVE_RECONNECT` | 零额外 LLM 调用；事件表回放 + live sink 尾随，精确续流 |
| token 阶段、上游已丢失（S2） | `PREFIX_CONTINUE` | 从事件表还原已生成 `token` 前缀 `prefix`；用 `ChatService.assembleStream` 的同一 `ChatClient` 重建 prompt：`system` + `history` + `user(req.getMessage())` + `messages(List.of(new AssistantMessage(prefix)))`（`ChatService.java:171-181` 已使用 `promptSpec.messages(history)`）触发续写；仅当控制行 `RESUMED` CAS 成功时写一条 `ai_message`，避免重复计数 |
| 工具调用阶段且工具在 `RESUMABLE_TOOLS`（S3） | `TOOL_REPLAY` | 读取 `ai_agent_checkpoint.params_json` / `ai_checkpoint_stream.pending_call_id`，按 `AgentCheckpointService.invokeResumableTool:489-501` 语义重放只读工具，补发 `tool_end`，把结果作为上下文继续模型流；若对应 HITL 已由 `resumeApproved` 执行成功（`RESUMED` + `cp-<24hex>` 标记消息），直接复用 `result_text` 补发 `tool_end` 而**不再执行工具** |
| 工具为非白名单 / MCP / 沙箱 / 写工具，或前缀超长、含未闭合工具调用 | 降级 | 控制行 CAS 到 `RESUME_FAILED`（`last_error` 截断 500），发 `error` 4091；**已持久化的部分输出仍可通过 `/api/checkpoints/{key}/events` 与恢复中心查看**，不自动重试、不重复调用有副作用工具 |

说明：`PREFIX_CONTINUE` 属于语义续写，额外消耗 token，可能出现语气/格式衔接瑕疵；UI 在 `done` 前始终展示「续传中」且不将片段当作最终答案。

### 3.6 与 HITL 7 态及现有钩子的衔接

- **两套状态机边界**：`ai_agent_checkpoint` 的 7 态只管「审批放行后的只读工具执行」，由 `HitlApprovalService.createPending:95` → `safeOnApprovalResolved:193` / `syncCheckpointToDbDecision:370` → `AgentCheckpointService.resumeApproved:372` 驱动；`ai_checkpoint_stream` 的 6 态只管「长流输出与续写」。
- **关联字段**：`ai_checkpoint_stream.pending_approval_id` 与 `pending_checkpoint_key` 在 `ObservableToolCallback.java:75` 触发 `createPending` 后写入；`pending_call_id` 对应 `ObservableToolCallback.java:60` 的 `callId`。
- **断连宽限期内的 HITL 保护**：`ChatService.cancelPendingApproval:311-320` 延迟到宽限期结束才调用 `hitlApprovalService.cancelPending`（`HitlApprovalService.java:220-240`），避免网络闪断把 `PENDING` 审批误标 `TIMEOUT` 及 `expireIfStale` 误标 `EXPIRED`。
- **审批决议后的两条互斥路径**（沿用 `HitlApprovalService.finalizeDecision:319-334` 与 `AgentCheckpointService.claimLiveExecution:267-299`）：
  1. 在线会话仍持有 `CompletableFuture`：`claimLiveExecution` CAS 到 `RESUMED`（文案「已由在线会话同步执行（无需手动恢复）」），原线程执行工具并继续推流；流式控制行记录 `tool_end` 后续流；
  2. 在线会话已消亡：用户在恢复中心点「执行恢复」→ `POST /api/checkpoints/{key}/resume` 走 `APPROVED_PENDING_RESUME → RESUMING → RESUMED` 并 `appendAssistantMessage` 写带 `cp-<24hex>` 标记的消息（`AgentCheckpointService.java:521-569`）；随后前端以 `resumeCheckpointKey` 调 §3.3 续流入口，用 `TOOL_REPLAY` 把 `result_text` 补发 `tool_end` 并继续模型流。
- **卡死 `RESUMING` 不回滚**：`AgentCheckpointService.sweepExpired:330-357` 对超过 10 分钟卡住的 HITL `RESUMING` 只 CAS 到 `RESUME_FAILED`（at-most-once），流式续传必须检查该终态并降级，不得绕过。

### 3.7 安全设计

- **归属与租户隔离**：所有事件写入/查询/重放/租约 SQL 均带 `user_id = SecurityUtils.currentUserId()`；读取后二次校验 `userId.equals(row.getUserId())`（照 `AgentCheckpointService.getMine:463-479` 与 `CheckpointRedteamTest` 的纵深防御）；`session_id` 归属用 `HistoryService.getOwnedSession:86-93` 校验。
- **防越权重放**：`TOOL_REPLAY` 先过 `AgentCheckpointService.isResumableTool:584` 与 `RESUMABLE_TOOLS` 白名单，执行期间 `ToolContextHolder.bind(userId)` + `finally clear()`（保证 `executeReadOnlySql` AST 租户护栏生效）；拒绝重放任何 MCP / 写工具 / 沙箱工具。
- **防重复执行**：控制面 CAS lease + 事件表 `uk_cpe_key_seq` + `done` 唯一终态 + 客户端 `lastSeq` 去重；同一 `resume_token` 幂等重连。
- **脱敏与配额**：落库与 SSE 的 `payload_json` 复用 `ToolParamMasker.maskAndTruncate`（`ObservableToolCallback.maskedParams:202-204`）与 `ErrorTextSanitizer.scrubSensitive`；`ai_checkpoint_event` 不记录 API Key/header；事件数、payload 大小、TTL、限流（`RateLimitFilter` 的 `/api/chat/**` 30/min）共同限制资源消耗。
- **取消/断连清理**：`doFinally` 按 `lease_owner == nodeId` 释放租约与 `SessionTurnLockRegistry`；显式 `/api/chat/stop` 才 dispose 上游并收尾；异常路径统一经 `ChatService.friendlyErrorMessage:290-305` 输出友好文案，不泄露内部地址/密钥。

### 3.8 前端交互与 API 契约变更

| 文件 | 变更点 |
| :--- | :--- |
| `frontend/src/utils/sseParser.js` | `parseBlock` 同时提取 `id:` 字段，返回 `{event, data, raw, id}`；`sseParser.test.mjs` 补充跨 chunk `id` 用例 |
| `frontend/src/views/chat/ChatView.vue` | `dispatchStreamEvent:450-512` 增加 `eventName === 'resume'` 分支（满足 `scripts/check-contracts.mjs` 的 C-SSE 校验）与 `seq <= lastSeq` 去重；`send:514-627` 在 `meta` 中记录 `checkpointKey` 并缓存 `{sessionId, checkpointKey, lastSeq, lastEventId}` 到 `sessionStorage`（键前缀 `agent_platform_`，可被 `clearAuth` 一并清理）；网络异常/意外 EOF 时显示「连接中断，正在续传…」并指数退避自动调用 `GET /api/chat/stream?resumeCheckpointKey=&lastSeq=`，提供手动「立即续传」按钮；`stopStream:432-442` 显式调 `/api/chat/stop` 且不触发自动续传 |
| `frontend/src/views/checkpoint/CheckpointsView.vue` | 合并展示 `ai_checkpoint_stream` 记录；`SUSPENDED` 展示「续传流式输出」按钮跳转 `/chat?sessionId=<id>&resumeCheckpointKey=<key>`；`RESUMED`/`RESUME_FAILED` 提供「查看已生成片段」弹窗（读 `/api/checkpoints/{key}/events`） |
| `frontend/src/utils/checkpointMeta.js` | 新增流式状态标签与 `isResumable` 对 `SUSPENDED` 的支持，同步更新 `checkpointMeta.test.mjs` / `checkpointMetaFlow.test.mjs` |
| `scripts/check-contracts.mjs` | 新增 `GET /api/chat/stream`、`GET /api/checkpoints/{checkpointKey}/events`、`POST /api/chat/stop` 后运行 `node scripts/check-contracts.mjs` 校验 A（HTTP 路径）/ C（SSE 事件名）/ D（字段）一致性 |

`api/request.js` 无需改动：SSE 走 `fetch` 携带 `Authorization: Bearer <token>`（`ChatView.vue:550-564`），事件查询走既有 axios 拦截器。

### 3.9 备选方案与权衡

| 方案 | 优点 | 缺点 / 结论 |
| :--- | :--- | :--- |
| **A（推荐）MySQL 事件表 + DB 租约** | 与现有 MySQL/Flyway 一致、无新中间件、重启可回放、事务与归属校验简单 | 每批 token 有 DB 写放大；需批合并与 TTL 清理。**P1/P2 采用** |
| B：Redis Stream 作为事件事实来源 | 写入低延迟、天然消费组 offset | Redis 在当前架构中已降级为可失败依赖（`HistoryService` 全部 try-catch 忽略异常）；Redis 丢数据会破坏续传事实来源。仅作 A 的可选热尾随加速，P3 再评估 |
| C：扩展 `ai_message` 存增量片段 | 不新增表 | 破坏每轮一条消息语义、`message_count`、`buildHistory` 2000 字截断与缓存 epoch，**否决** |
| D：修改 V5 `ai_agent_checkpoint` 加流式字段 | 单表统一查询 | 撞 `FlywayCheckpointSchemaSmokeTest.checkpointTableColumnsAndIndexesMatchDdl` 的列集合断言，且把 HITL at-most-once 语义与流式可重试语义耦合，**否决** |

---

## 4. 分阶段落地计划

- **P1 已落地（2026-12-31）**：V6 迁移（`ai_checkpoint_stream` / `ai_checkpoint_event`）、实体/Mapper、`CheckpointStreamService`（seq 分配 / 归属校验 / 上限降级 / 清扫）、`ChatService` setter 注入（断连宽限期 `app.checkpoint.stream-disconnect-grace-ms` 默认 5000ms、`stopStream`、`resumeStream` LIVE_RECONNECT 回放+尾随）、`ChatController` 新增 `GET /api/chat/stream` 与 `POST /api/chat/stop`、前端 `sseParser` 解析 `id:` 与 `ChatView` 自动续传/显式停止已实现；后端全量 820 tests 通过、前端 97 + 129 通过、`check-contracts` ERROR=0/WARN=0。**P2 第一片已落地（同日，子智能体实现）**：`GET /api/checkpoints/{checkpointKey}/events?afterSeq=&limit=` 事件分页查询（归属校验 404、limit 钳制 1..500、仅暴露 seq/event/data/createdAt 安全字段）；新增 `ChatStreamMvcContractTest`（11 用例）与 `AgentCheckpointEventsControllerTest`（7 用例），后端全量 838 tests 通过。P2 余项（跨进程前缀续写 `PREFIX_CONTINUE` / 只读工具重放 `TOOL_REPLAY` / 租约 CAS 跨实例认领 / 恢复中心片段展示）待做。
- **P2 PREFIX_CONTINUE 已落地（2026-12-31，提交 c473c38）**：`CheckpointStreamService.claimResume/renewLease/releaseClaim` DB 租约 CAS（跨实例认领、心跳续租、退让回 SUSPENDED）；`ChatService.resumeStream` 对 SUSPENDED/崩溃节点遗留行先 CAS 认领再语义续写——重建 prompt（system + 既有历史 + `AssistantMessage(prefix)` + 续写指令）流式生成至唯一 `done`，会话锁 4090 退避并归还租约，工具中断/未决审批/缺前缀/前缀超长（>12000 字符）降级 `RESUME_FAILED` + `error 4091`；`HistoryService.findOwnedMessage` / `replaceAssistantMessage` 将宽限期已落库的半截 assistant 消息**原位补全**（不重复计数）；客户端断连不终止续写（继续生成并落库，随后可回放）。新增 `GET /api/checkpoints/streams` 恢复中心列表端点与 `SseResumePrefixContinueTest`（5 用例），后端全量 843 tests 通过。
- **恢复中心前端已落地（同日，子智能体实现，提交 b02d537）**：`CheckpointsView.vue` 流式续传卡片（列表 + 七态标签）、片段查看 dialog（events 端点）与 SUSPENDED 行原位续传（fetch 消费 `GET /api/chat/stream`，SSE id 水位去重、done/error/EOF 分类处理）；`checkpointMeta.js` 七态纯函数 + 测试。`npm test` 101/101、`vitest` 129/129、`build` exit 0、契约 0 告警。**P2 至此全部落地**，余项仅 TOOL_REPLAY（推迟 P3，见上）与 tx2c4g 真实环境部署实测。
- **TOOL_REPLAY 决策调整**：P1 事件日志中的 `tool_start` 参数为 `ToolParamMasker` 脱敏后快照，无法忠实重放；P2 将工具阶段中断统一降级为 `RESUME_FAILED` + 4091（已生成内容可通过 events 端点查看）。忠实的只读工具重放需在 P3 为白名单工具持久化未脱敏参数快照（或复用 `ai_agent_checkpoint.params_json` 的 HITL 路径）后再实现，本文档 §3.5 的 S3 行以此为准。

### P1：同进程断连重连 + 事件日志（推荐第一阶段，独立可交付）

- **范围**：V6 两表；`AiCheckpointStream` / `AiCheckpointEvent` 实体与 Mapper；`CheckpointStreamService`（open/append/load/lease CAS/心跳）；`ChatService` 注入（沿用 `setSandboxAgentTools` 的 setter 注入模式，避免破坏 `SseFixture` 的 11 参构造器）；`ChatController` 新增 `GET /api/chat/stream?resumeCheckpointKey=&lastSeq=`；断连宽限期与显式 `/api/chat/stop`；`sseParser.js` 的 `id` 解析与 `ChatView.vue` 自动重连。
- **涉及文件**：`V6__checkpoint_stream_event.sql`、`entity/`、`mapper/`、`service/CheckpointStreamService.java`、`service/ChatService.java`、`controller/ChatController.java`、`controller/ChatController` 对应 MVC 契约测试、`frontend/src/utils/sseParser.js`、`frontend/src/views/chat/ChatView.vue`、`scripts/check-contracts.mjs` 校验。
- **测试要点**：事件 seq 连续与 `uk_cpe_key_seq` 去重；重连只补发 `seq > lastSeq`；`done` 恰好一次；宽限期内上游不被 dispose；显式 stop 立即 dispose 并释放锁；跨用户 `resumeCheckpointKey` 返回 404/409。
- **验证方式**：`mvn test`（重点 `ssebackpressure` / `schema` / `propguard` / `bootsmoke`）、`npm test` + `node scripts/check-contracts.mjs`；在 `tx2c4g` 真实环境用真实云端模型发起长回答，浏览器 DevTools 断网 → 刷新 → 自动续传，核对 `ai_checkpoint_event` 无重复片段且仅一条 `done`。
- **复杂度/风险**：中 / 低（不改 LLM 调用语义，只改断连生命周期与事件落库）。

### P2：进程重启恢复 + 续写/重放/降级

- **范围**：`PREFIX_CONTINUE` 与 `TOOL_REPLAY` 续写编排；`RESUMING` 租约到期转 `SUSPENDED` 与 `AUTO_EXPIRED` 清扫；HITL 宽限期保护与 `pending_checkpoint_key` 联动；`GET /api/checkpoints/{key}/events`；恢复中心片段展示；不可恢复点降级 `RESUME_FAILED` + 4091。
- **涉及文件**：`CheckpointStreamService.java`、`service/ChatService.java`、`service/HitlApprovalService.java`（仅调宽限期相关钩子）、`service/AgentCheckpointService.java`（复用 `invokeResumableTool` 的可见性/共享入口）、`frontend/src/views/checkpoint/CheckpointsView.vue`、`checkpointMeta.js`。
- **测试要点**：模拟 `SUSPENDED` 后前缀续写只写一条 `ai_message`；只读工具重放一次且绑定 `ToolContextHolder`；HITL `claimLiveExecution` 与手动 `resumeApproved` 互斥；卡死 `RESUMING` 不回滚；非白名单工具降级且不重复执行。
- **验证方式**：`tx2c4g` 上长回答中途 `docker compose -f docker-compose.prod.yml restart backend`，验证已生成片段可读、续写成功或明确降级；HITL 审批通过后重启再恢复并观察流式输出。
- **复杂度/风险**：中高 / 中（续写质量依赖模型，需防重复 prefix 与重复 token 计费）。

### P3：恢复中心统一视图、多节点热尾随与可观测性（可选）

- **范围**：合并列表分页与统一状态展示；Redis Stream 可选热尾随提示（DB 仍为事实来源）；OTel Span / 指标（`checkpoint.stream.resume_total`、`checkpoint.stream.replay_events`）；运维手册补充恢复与清理说明。
- **验证方式**：双实例滚动重启场景下同一 `resumeCheckpointKey` 仅一个节点持有租约；`GET /api/checkpoints` 列表与状态筛选正确。
- **复杂度/风险**：中 / 低。

---

## 5. 测试策略与可复用基建

| 层次 | 用例清单 | 可复用基建 |
| :--- | :--- | :--- |
| 单元（Service） | `CheckpointStreamService` 的 seq 分配/批量插入、CAS lease 成功与冲突、`resume_token` 幂等、事件上限与截断、`AUTO_EXPIRED` 清扫；`sweepExpired` 新分支 | `service/AgentCheckpointServiceTest.java`、`AgentCheckpointSweepFixTest.java`、`HitlCheckpointHookTest.java`、`HitlCheckpointRaceHardeningTest.java` |
| SSE 契约与背压 | 重连回放 `seq > lastSeq` 且顺序不变；回放+live 尾随不重不漏；恰好一个 `done` / `error`；断连宽限期内上游存活、显式 stop 释放锁；重连后 4090/4092 错误事件 | `ssebackpressure/SseFixture.java`、`ControllableChatModel.java`、`SseSupport.java`、`SseEventSequenceTest.java`、`SseCancelDisconnectTest.java`、`SseBackpressureOrderTest.java`、`service/ChatTurnReliabilityTest.java` |
| HITL/安全红队 | 跨用户 `resumeCheckpointKey` 与事件查询不可读；非白名单工具不重放；`ToolContextHolder` 绑定与 `finally` 清理；`ToolParamMasker` 脱敏；`claimLiveExecution` 与 `resumeApproved` 互斥 | `redteam2/CheckpointRedteamTest.java`、`toolguard/CheckpointResumableWhitelistGuardTest.java`、`hitlmask/HitlParamMaskingCallbackTest.java`、`HitlApprovalPersistenceMaskTest.java`、`ToolParamMaskerTest.java`、`service/HitlApprovalServiceFixTest.java` |
| MVC/Schema/配置守护 | 新端点路径与响应结构、401/404/409 映射；V6 迁移版本连续、实体字段与 DDL 一致、`app.*` 配置无幽灵键；全上下文装配不炸 | `controller/AgentCheckpointControllerTest.java`、`mvccontract/AbstractMvcContractTest.java`、`schema/MigrationVersionOrderTest.java`、`schema/SchemaConsistencyGuardTest.java`、`smoke/FlywayCheckpointSchemaSmokeTest.java`、`bootsmoke/StartupWiringSmokeTest.java`、`propguard/YmlPropertyConsistencyTest.java`、`propguard/ValuePlaceholderConsistencyTest.java` |
| 前端单测 + 契约 | `sseParser` 的 `id` 提取与半块跨包；`lastSeq` 去重与退避重试；`checkpointMeta` 新状态标签与 `isResumable`；`node scripts/check-contracts.mjs` | `frontend/src/utils/sseParser.test.mjs`、`sseChunkDecode.test.mjs`、`checkpointMeta.test.mjs`、`checkpointMetaFlow.test.mjs`、`approvalRestore.test.mjs`、`sbxViewGuard.test.mjs`、`scripts/check-contracts.mjs` |
| E2E（真实环境） | `tx2c4g`（`http://124.220.175.242:8080`，见 `docs/deployment.md:186`）+ 真实云端模型：① 浏览器断网重连续流；② 后端重启前缀续写/降级；③ HITL 审批后重启恢复；④ 长流 TTL 清理后事件表行数回落 | 生产 4 文件叠加启动、真实 MySQL/Redis、真实云端模型；核对 `ai_checkpoint_stream` 状态、`ai_checkpoint_event` seq 与 `ai_message` 条数 |

---

## 6. 现有架构约束与风险

1. **Spring AI `Flux<ChatResponse>` 不可跨进程迁移**：`ChatService.java:185-190` 的订阅绑定在单个 JVM 的 `boundedElastic` 线程，S1 的 live 尾随只能同实例；多实例场景需依赖 S2 降级。
2. **`doOnCancel` 与现有 `SseCancelDisconnectTest` 语义冲突**：该测试断言断连即 dispose 上游并释放锁（`SseCancelDisconnectTest.java:44-76`）。引入宽限期后必须同步更新该契约测试，并明确「显式 stop 仍立即 dispose」，否则会破坏既有取消语义。
3. **HITL 120 秒超时与 24 小时 checkpoint TTL 不对齐**：`HitlApprovalService.DEFAULT_TIMEOUT_SECONDS = 120`（`:37`）而 `app.checkpoint.ttl-hours = 24`；长流若卡在 HITL 审批，宽限期只能缓解闪断，小时级等待仍需通过恢复中心手动触发，不能指望在线线程一直挂着。
4. **双写一致性窗口**：事件先落库再推 SSE，若推流前进程崩溃，控制行 `STREAMING` 与事件表 `last_seq` 可能短暂不一致；恢复时以 `ai_checkpoint_event` 的 `MAX(seq)` 为准做一次对齐后再分配新 seq，避免空洞。
5. **续写重复计费与重复文本**：`PREFIX_CONTINUE` 会把前缀作为 `AssistantMessage` 注入（`HistoryService.toSpringMessages:292-302` 已支持），模型可能复述前缀；需限制续写次数（如每 checkpoint 最多 2 次）并在 UI 明确标注「续传中」。
6. **测试守护脚本需同步**：`scripts/check-contracts.mjs` 的 C-SSE 会扫描 `ChatService.java` / `ObservableToolCallback.java` / `ToolExecutionContext.java` 的 `emit("...")` 并要求 `ChatView.vue` 有对应 `eventName === '...'` 分支；新增 `resume` 事件必须两端同步，`FlywayCheckpointSchemaSmokeTest` 与 `SchemaConsistencyGuardTest` 也要随 V6 新实体一并验证。
7. **`ChatService` 构造器脆弱性**：`SseFixture.java:127-129` 与 `StartupWiringSmokeTest` 依赖 11 参构造器，新增 `CheckpointStreamService` 应沿用 `setSandboxAgentTools` 的 `@Autowired(required = false)` setter 注入，避免大规模改测试夹具。
