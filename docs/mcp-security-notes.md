# MCP 凭证与 Header 安全说明

## 背景

MCP server 配置（`ai_mcp_server.headers_json`）可承载自定义 HTTP 头，常见敏感形式包括
`Authorization: Bearer <token>`、`X-Api-Key`、`X-Token`、`Cookie` 等。本说明记录当前版本的
存储/回显/更新合并策略、运行时保护边界与后续演进方向。

## 现状核查结论

- **存储**：`headers_json` 目前以明文 JSON 落库（TEXT 列），与 `AiModelProvider.apiKeyEnc`
  的 AES-256-GCM 列加密模式不同；MCP 配置尚未接入统一列加密。
- **回显**：`McpClientService.toVO(...)` 原先把数据库中的 `headers` 原样映射进前端响应，
  敏感凭证会在列表/详情/同步接口明文回显。
- **更新合并**：`applyFields` 以请求提交的 `headers` 整体覆盖库内记录；前端当前 MCP 弹窗
  不回显/不提交 headers，编辑保存时存在把既有凭证清空的风险。
- **归属隔离**：写路径（create/update/delete/sync）均经服务层 `requireOwned` 校验
  `userId`，跨用户操作抛 `FORBIDDEN`；controller 侧的库内读取为只读，所有权校验仍以
  服务层为准。
- **会话/工具缓存**：update/delete 会调用 `invalidateSession(server)` 关闭并剔除对应用户
  维度的 SSE 会话；工具回调按 Agent 请求现场构建，不存在跨请求残留的回调注册表。

## 当前加固方案（Controller 出参脱敏 + 更新时掩码保留原值）

### 1. 响应脱敏（不污染运行时实体）

`common/McpHeaderGuard` 提供纯静态工具：

- `isSensitive(name)`：大小写不敏感命中 `authorization` / `api-key` / `apikey` /
  `api_key` / `token` / `secret` / `password` / `cookie` 即视为敏感头。
- `mask(headers)`：返回**副本**，敏感值替换为固定掩码 `******`，输入 map 不被修改；
  `null`/空输入返回空 map。

`McpServerController` 在 list / create / update / sync 出参上对 VO 头部副本做脱敏：

```java
vos.forEach(vo -> vo.setHeaders(McpHeaderGuard.mask(vo.getHeaders())));
```

脱敏只作用于返回给前端的 VO 副本；数据库实体与 `headersJson` 不被改写。

### 2. 更新时掩码保留原值

前端把掩码 `******` 回填时表示“保留原凭证”：

- `mergeForUpdate(incoming, stored)`：
  - 提交值等于 `******` 的敏感头 → 保留库内原值；库内无原值则丢弃该键，不落掩码字面量；
  - 非敏感/新提交值正常覆盖；
  - 未提交的既有头保留，避免编辑时清空既有凭证；
  - `incoming` 为 `null`/空 → 整图保留。

该合并在 controller 只读查询库内记录后完成，再交给服务层 `update`；服务层与运行时
调用链路（`discoverTools` / `invokeRemoteTool` 直接读取实体 `headersJson`）拿到的仍是
真实明文头。

### 3. 防御性解析

`parseHeaders(json, mapper)` 对 `null`/空白/非 JSON/非 map 结构降级为空 map，不抛异常。

## 运行时保护边界

- `McpClientService`（含 SSE 会话池、工具发现、远程调用）本版本未改动；运行时构造出站
  请求头时直接读取实体 `headersJson`，内部链路始终拿到真实凭证。
- 日志不回显 headers 明文；服务层现有日志仅记录 server 名称与工具数量。
- 本次未引入新的出站连接、未改动 MCP 端点 SSRF 校验（`SafeUrlValidator.validateMcpEndpoint`）。

## 后续演进（待统一列加密落地）

- 与模型供应商 `apiKeyEnc` 对齐：敏感头值加密落库，运行时读取时解密；可复用现有
  `CryptoUtil`（AES-256-GCM，`enc::` 前缀），并在 TypeHandler/服务层统一加解密。
- 前端 MCP 弹窗可补充 headers 编辑 UI：展示掩码占位，留空表示不修改，新值才提交。
- 加密落库前，DB 层静态保护依赖后续统一列加密演进；当前版本以“API 出参脱敏 + 更新合并
  保留 + 日志不回显”控制泄露面。
