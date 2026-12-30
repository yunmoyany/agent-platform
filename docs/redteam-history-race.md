# Red-team 报告：会话历史并发写入竞态 / 计数丢失更新 / 删除归属与清理

- 分支：`fix/history-session-race`（基于 main `ad650a051`）
- 范围：会话历史写入路径的并发竞态、消息计数丢失更新、会话删除的归属校验与级联清理、越权读排查
- 受保护（未改动）：`ChatService.java`、`ObservableToolCallback.java`、`AgentCheckpointService.java`、`KnowledgeBaseService.java`、`HitlApprovalService.java`、README / MCP / 沙箱文件
- 改动生产文件：`backend/src/main/java/com/agent/platform/service/HistoryService.java`
- 新增测试：`backend/src/test/java/com/agent/platform/service/HistoryRaceCleanupRedteamTest.java`

## 1. 确认的真实漏洞与基线失败证据

### 漏洞 1：消息计数读改写丢失更新（stale snapshot 覆盖原子自增）

- 位置：`HistoryService.appendUserMessage`（修复前 `updateById(session)` 位于原 147 行）。
- 机理：方法开头 `requireOwnedSession` 先把整行会话实体读入内存；并发两个 turn 先后完成时，后到的 `updateById` 会把读快照里**陈旧的 `message_count`** 整行写回，覆盖紧随其后的 SQL 原子自增 `incrementMessageCount`（`UPDATE ai_session SET message_count = COALESCE(message_count,0)+1 WHERE id=?`）。计数最终少增。
- 复现交错（`concurrentTurnsDoNotClobberCounterViaStaleUpdateById`）：
  1. mock `selectById(42L)` 返回 `messageCount=3` 的本人会话；
  2. 8 条线程经 `CyclicBarrier` 同时放开，各自调用 `appendUserMessage`；
  3. `ArgumentCaptor` 捕获每一次 `updateById` 入参，断言其 `messageCount` 必须为 `null`（陈旧计数不得进入 UPDATE）。
- 基线失败（修复前）：
  ```
  stale message_count must not be persisted by updateById (lost-update race)
  ==> expected: <null> but was: <3>
  ```
- 同性质路径：`renameSession` 同样持有读快照后 `updateById`，存在被并发自增覆盖的同一表面，一并剔除陈旧计数列。

### 漏洞 2：Cache-aside 旧快照回填竞态（并发 evict 后旧列表被写回缓存）

- 位置：`HistoryService.buildHistory`（修复前缓存未命中后无条件 `writeCache`，原 218–221 行）。
- 机理（经典 cache-aside 竞态）：
  1. 线程 A 读缓存未命中 → 查 DB；
  2. A 在 DB 返回前被调度抢占；
  3. 线程 B 写入新消息并 `evictCache` 清空历史缓存；
  4. A 恢复后把自己查到的**旧快照**无条件 `put` 回缓存，后续请求在 30 分钟 TTL 内长期读到缺最新消息的旧列表。
- 复现交错（`staleHistorySnapshotIsNotPushedBackAfterConcurrentEvict`）：
  1. 假 Redis Hash（field=limit，value=JSON 快照）+ 假 ValueOperations（epoch 计数）；
  2. `CountDownLatch dbQueried / releaseFill` 交错：reader 查到 DB 后阻塞在 latch；
  3. writer 执行 `appendUserMessage` 插入新消息并清缓存；
  4. 放开 reader，断言缓存 field `"10"` 不存在（旧快照不得复活）。
- 基线失败（修复前）：
  ```
  stale history snapshot was pushed back into the cache after concurrent eviction
  ==> expected: <false> but was: <true>
  ```

## 2. 排查后确认**无缺陷**的项（已写测试固化，不做过度修改）

- **删除归属校验**：`deleteSession` 先经 `requireOwnedSession`（`getOwnedSession` 比对 `userId`），外用户会话抛 `BusinessException(NOT_FOUND, "会话不存在或无权访问")`，且在抛错前不执行消息/会话删除。`deleteForeignSessionRejectedWithoutTouchingRows` 固化该行为。
- **级联清理（本人会话）**：先按 `session_id` 删除 `ai_message` 消息行，再 `deleteById` 会话，再清历史缓存。`deleteOwnedSessionCascadesMessagesAndEvictsHistoryCache` 用 captor 校验删除条件含 `session_id`，并校验缓存 key `agent:ctx:session:42` 被删。
- **越权读路径**：`listMessages`、`getOwnedSession`、`renameSession`、`appendUserMessage`、`appendAssistantMessage` 均先校验 `userId`；`SessionController` 全部路由均委托 `HistoryService` 并注入 `SecurityUtils.currentUserId()`，不存在绕过服务层直接 `selectById` 的读路径。`appendAssistantMessage` 会话缺失抛 NOT_FOUND、归属不符抛 FORBIDDEN，消息不插入、会话不更新。
- **语义缓存无会话维度**：`SemanticSearchCache.ScopeKey = (userId, kbIds, topK, threshold, mode)`，不含 sessionId，按任务要求不强加会话级失效。
- **附件 / 文档表**：实体中除 `ai_message` 外，`sessionId` 仅出现在 `AiAgentCheckpoint`、`AiApprovalRequest`、`AiToolLog`——三者属审批 / 审计 / 运行日志，归属受保护服务，保留审计轨迹不随会话删除级联；无附件 / 文档表引用 sessionId。

## 3. 修复方案与兼容措施

### 3.1 计数列不随读快照写回

- `appendUserMessage` / `renameSession` 在 `updateById` 前 `session.setMessageCount(null)`。
- MyBatis-Plus 默认 `FieldStrategy.NOT_NULL`，null 列不进入生成的 UPDATE，因此 UPDATE 只写 title / agent / model 等本次变更字段，计数列完全交给原子 SQL 自增。
- **兼容**：保留 `updateById(session)` 与 `incrementMessageCount(sessionId)` 两次调用，既有 `HistoryServiceFixTest.appendUserMessageUsesAtomicCounterIncrement` 对二者的 verify 不变；公开构造器签名未变，未新增 Spring 依赖。

### 3.2 缓存代次（epoch）回填防护

- 新增每会话缓存代次 key：`agent:ctx:session:<id>:epoch`（Redis String，`opsForValue().increment` 原子累加）。
- `buildHistory` 在查 DB 前记录 `epochBefore`；组装完快照、准备回填时比对 `currentEpoch == epochBefore`，不一致则**丢弃本次回填**（不写缓存，下次未命中再查 DB）。
- 写路径（`appendUserMessage` / `appendAssistantMessage` / `deleteSession`）在 evict 前 `bumpEpoch`，使任何在途 reader 的旧快照回填被拒绝。
- **降级与 mock 兼容**：Redis 缺失 / mock 未 stub `opsForValue` 时按 epoch 0 处理；所有代次读写均吞异常，不抛 NPE、不影响主流程。既有 `HistoryServiceTest`、`HistoryCacheEdgeReproTest` 等未 stub value-ops 的 mock 场景行为保持原样。
- 代次 key 不随 evict 删除：evict 只清历史 Hash；代次跨 evict 持续单调递增，避免「evict 后代次归零、reader 快照 0 又匹配通过」的漏洞。

## 4. 测试统计

- 全量 `mvn-throttled.ps1 test`：**101 个测试类，500 个用例，Failures=0，Errors=0，Skipped=0，BUILD SUCCESS**（统计自 surefire txt 报告汇总）。
- 红队新增类 `HistoryRaceCleanupRedteamTest`：4 用例，3 次连跑全部通过：
  - 第 1 次：5.292 s，4/4；
  - 第 2 次：5.668 s，4/4；
  - 第 3 次：8.874 s，4/4。
- 既有历史相关回归（`HistoryServiceTest`、`HistoryServiceFixTest`、`SessionBoundaryFixTest`、`HistoryOwnershipReproTest`、`HistoryCacheEdgeReproTest`、`MainGapFixTest`）：22/22 全绿。
- 未改动任何功能 / 安全正确性断言；未放宽既有校验。

## 5. 边界与未决

- 代次计数存于 Redis 单 key；多副本部署下 `increment` 为原子操作，回填判定基于最终读到的代次值，窗口内极小概率的「代次相同但快照已旧」不影响正确性——最坏情况是缓存一次旧快照，下一次写即被 evict。
- Checkpoint / Approval / ToolLog 的会话级级联清理涉及受保护服务，本次未动；如需随会话删除，应在对应服务内单独评估审计保留策略。
