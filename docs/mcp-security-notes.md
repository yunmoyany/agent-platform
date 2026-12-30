# MCP 凭证与 Header 安全说明

## 背景

MCP server 配置（`ai_mcp_server.headers_json`）可承载自定义 HTTP 头，常见敏感形式包括
`Authorization: Bearer <token>`、`X-Api-Key`、`X-Token`、`Cookie` 等。本说明记录当前版本的
存储/回显/更新合并策略、运行时保护边界与后续演进方向。

## 现状核查结论

- **存储**：`headers_json` 落库为 AES-256-GCM 加密信封（`enc::` 前缀 + Base64(IV+密文)，
  整图 JSON 整体加密，复用 `CryptoUtil`），库内不再保存明文 `Authorization`/`api_key` 等
  凭证；历史明文 JSON 行无需迁移，读取时透明兼容。
- **回显**：`McpClientService.toVO(...)` 返回解密后的头部副本，再由 controller 经
  `McpHeaderGuard.mask(...)` 把敏感值替换为固定掩码 `******`，前端响应中既不出现明文
  secret，也不出现 `enc::` 密文。
- **更新合并**：更新时先解密库内原值得到明文头 Map，再交 `McpHeaderGuard.mergeForUpdate`
  做掩码保留合并，最后整体加密写回；提交 `******` 或未提交的既有头保留库内真实凭证。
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

### 3. 落库加密（headers at rest）

`McpClientService` 通过 `CryptoUtil`（AES-256-GCM，`enc::` 信封）对 headers 整图 JSON 加密：

- **写入**：合并后的头部 Map 序列化为 JSON，明文超过 32KB 直接抛业务异常拒绝落库；
  序列化/加密失败均向上抛业务异常，**不静默降级为明文写库**。
- **更新**：先 `decrypt` 库内 `headersJson` 得到明文 Map → `mergeForUpdate` 掩码保留合并
  → 重新加密写回；掩码字面量与密文都不会被当作新值再次加密落库。
- **读取**：`parseHeaders` 先解密再解析；`CryptoUtil.decrypt` 对不带 `enc::` 前缀的历史
  明文行原样返回，旧数据透明可读。损坏/无法解密的信封抛通用业务错误，文案不回显密文或密钥。
- **密钥注入**：`CryptoUtil` 字段默认使用与 `CryptoUtil` `@Value` 一致的默认密钥兜底，
  兼容既有 `new McpClientService(...)` 测试构造；Spring 启动时经 `@Autowired(required=false)`
  setter 注入真正配置的 bean。
- 加密/解密只在服务层内存中完成；出站请求头在内存中短暂持有解密后的真实值，日志不打印明文头。

### 4. 防御性解析

`parseHeaders(json, mapper)` 对 `null`/空白/非 JSON/非 map 结构降级为空 map，不抛异常；
损坏信封的解密失败在进入 JSON 解析前以业务异常上报。

## 运行时保护边界

- 运行时工具发现（`discoverTools`）、远程调用（`invokeRemoteTool`）与 SSE 建连读取实体
  `headersJson` 后先解密再构造出站请求头，内部链路始终拿到真实凭证；连接池单飞/容量/
  失效治理逻辑未改动。
- 日志不回显 headers 明文；服务层现有日志仅记录 server 名称与工具数量。
- 本次未引入新的出站连接、未改动 MCP 端点 SSRF 校验（`SafeUrlValidator.validateMcpEndpoint`）。

## 后续演进

- 可进一步将整图加密改为逐值加密（敏感值单独加密、非敏感头明文），或下沉到 MyBatis
  TypeHandler 统一处理；当前方案在服务层边界完成加解密，实体字段映射不变。
- 前端 MCP 弹窗可补充 headers 编辑 UI：展示掩码占位，留空表示不修改，新值才提交。
- 历史明文行在下次编辑保存后自动转为加密信封；无需一次性数据迁移脚本。
