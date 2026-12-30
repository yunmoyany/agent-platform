# 全栈契约静态交叉校验报告

- 分支：`chore/contract-checker`
- 校验脚本：`scripts/check-contracts.mjs`（纯 Node.js 标准库实现，仅依赖 `node:fs` / `node:path` / `node:url`，不依赖 Maven、数据库、浏览器或任何 npm 包）
- 基线扫描日期：2026-12-30
- Node 版本：v22.23.2

## 1. 运行方式

在仓库根目录执行：

```bash
# 默认模式：输出全部 ERROR / WARN / INFO，无论是否存在问题，退出码恒为 0
node scripts/check-contracts.mjs

# 严格模式：存在任意 ERROR 级问题时退出码为 1，可接入 CI 拦截
node scripts/check-contracts.mjs --strict
```

脚本路径基于脚本所在目录解析 `../backend`、`../frontend`，不依赖运行时当前工作目录（cwd）。
扫描范围：后端 `backend/src/main`（排除 `src/test`），前端 `frontend/src`（排除 `*.test.mjs` 与依赖产物目录）。

## 2. 检查项说明

| 编号 | 检查器 | 比对内容 | 级别 |
| --- | --- | --- | --- |
| A | HTTP API 端点匹配 | 后端 `@RestController` 类前缀 + 方法级 `@GetMapping/@PostMapping/@PutMapping/@DeleteMapping/@PatchMapping/@RequestMapping(method=...)` 组合出的 `(METHOD, 路径模板)` 集合，与前端 `request.get/post/put/delete(...)`、`request({ url, method })`、原生 `fetch(url, { method })`（未写 method 时按浏览器默认 GET）调用逐一比对；模板段 `{var}` 匹配任意非空段，URL 先去 query、模板插值归一化后再比对 | 未匹配报 **ERROR** |
| B | 前端路由可达性 | 解析 `router/index.js` 的 `path:` 路由表，扫描 `router.push/replace`、静态 `<router-link to>`、`<el-menu-item index>`、导航配置对象中的 `path:` 硬编码路径；动态变量/表达式（如 `router.push(redirect)`、`:to="item.path"`）跳过断言；去 query 后比对 | 未注册路径报 **ERROR** |
| C | SSE 事件名一致性 | 后端 `ChatService.java`、`ObservableToolCallback.java`、`ToolExecutionContext.java` 中 `ctx.emit("x")` / `emit("x")` / `.event("x")` 发射的事件名，与前端 `ChatView.vue` 中 `case 'x'`、`event/eventName/type === 'x'` 消费的事件名集合交叉比对 | 后端发前端未处理 / 前端处理后端未发射，均报 **WARN** |
| D | 请求体字段名对齐 | 收集后端 DTO / Entity / Service 内部 Req 类的 `private` 字段及 `@JsonProperty/@JsonAlias` 映射名；抽取前端 `request.post/put` 的请求体对象（含引用的 `reactive/ref` 表单）与 `JSON.stringify({...})` 中的 camelCase 键名，抽查是否能在后端字段集合中找到 | 未命中报 **WARN**（启发式，需人工复核） |
| E | 权限与匿名接口标注核对 | 汇总后端 `@RestController` 数量、`@PreAuthorize` 注解数量、`SecurityConfig` 中 `permitAll` 匿名路径清单 | 仅 **INFO**，不做断言 |

解析器已先剥离 `//` 行注释与 `/* */` 块注释（保留换行以维持行号），避免注释里的旧代码误报。

## 3. 基线扫描结果

### 3.1 统计汇总

| 检查项 | 数量 |
| --- | --- |
| A 后端解析出的 HTTP 端点数 | 51 |
| A 前端解析出的 HTTP 调用数 | 62 |
| B 注册路由数 | 10 |
| B 静态导航目标数 | 28 |
| C 后端发射 SSE 事件数 | 9 |
| C 前端消费 SSE 事件数 | 9 |
| D 后端字段名数 | 254 |
| D 前端请求体字段名数 | 32 |
| **ERROR** | **0** |
| **WARN** | **0** |
| **INFO** | **3** |

### 3.2 两种运行模式退出码

- `node scripts/check-contracts.mjs`：退出码 **0**（基线无 ERROR）。
- `node scripts/check-contracts.mjs --strict`：退出码 **0**（基线无 ERROR；若出现 ERROR 则退出码 1）。

### 3.3 后端 HTTP 端点分布（A）

| Controller | 类前缀 | 端点数 |
| --- | --- | --- |
| AgentController | `/api/agents` | 4 |
| ApprovalController | `/api/approvals` | 2 |
| AuthController | `/api/auth` | 4 |
| BuiltinMcpController | `/api/mcp-builtin` | 1 |
| ChatController | `/api/chat` | 2 |
| EvalController | `/api/eval` | 9 |
| HealthController | `/api` | 1 |
| KbController | `/api/kb` | 10 |
| LogController | `/api/logs` | 2 |
| McpServerController | `/api/mcp` | 5 |
| ModelProviderController | `/api/providers` | 8 |
| SessionController | `/api/session` | 5 |
| **合计** |  | **51** |

### 3.4 SSE 事件对齐（C）

后端发射与前端消费的事件名集合完全一致，两侧均为：

`meta`、`token`、`error`、`done`、`tool_start`、`tool_end`、`approval_required`、`approval_resolved`、`citation`。

### 3.5 权限与匿名接口（E，INFO）

- `@RestController` 控制器数量：**12**
- `@PreAuthorize` 注解数量：**0**（本项目鉴权统一由 `JwtAuthFilter` + `SecurityConfig` 处理，方法级未使用 `@PreAuthorize`）
- `SecurityConfig` permitAll 匿名路径：
  `/api/health`、`/api/auth/login`、`/api/auth/register`、`/api/mcp-builtin/rpc`、`/swagger-ui/**`、`/swagger-ui.html`、`/v3/api-docs/**`、`/actuator/health`、`/actuator/prometheus`

## 4. 已确认的真实问题清单

**本次基线扫描未发现真实的前端契约 Bug**：

- A：62 处前端 HTTP 调用的方法与路径模板均能匹配后端端点，不存在调用不存在接口或 HTTP 方法不一致的情况。
- B：28 处静态路由跳转均指向已注册路由，不存在跳转未注册页面的情况。
- C：SSE 事件名前后端一一对应，不存在改名遗留或遗漏处理。
- D：前端请求体字段名均能在后端 DTO/Entity/Req 字段集合中找到，未发现可疑拼写错位。

> 说明：`fetch('/api/chat/stream', { method: 'POST', ... })` 与后端 `@PostMapping("/stream")` 方法一致；该调用若在后续版本中去掉 `method` 字段，会被检查器按默认 GET 判定为方法不一致并报 ERROR。

## 5. 已知限制（启发式，非类型级校验）

1. 脚本为正则/文本静态分析，不执行类型推断与跨文件数据流追踪；动态拼接的 URL、运行时才确定的路径仅做模板归一化，不做精确解析。
2. 检查 D 为抽查性质：仅比对请求体 camelCase 键名，未覆盖查询参数（`params`）、表单 `FormData` 字段与响应体字段；后端通过 `Map<String,Object>` 接收的请求体不参与字段比对。
3. 路由表以 `frontend/src/router/index.js` 为唯一来源；运行时动态注册的路由不在扫描范围。
4. 检查 A 支持在脚本内 `API_WHITELIST` 常量中登记非 REST 特殊调用并注明原因，当前为空。
5. 本脚本不替代后端单元测试与接口联调，仅用于 CI 中尽早拦截明显的接口错位、路径拼写与事件改名遗留问题。
