# Docker 隔离 Python 代码沙箱（Code Sandbox）

`agent-platform` 的代码执行沙箱以 **默认关闭、显式启用** 的安全基线交付。本模块提供认证用户调用的 Python 代码执行 REST API，**绝不在宿主机操作系统用户下直接运行 Python**；未启用或 Docker 不可用时会明确返回状态而不执行任何代码。

## 1. 安全基线

每次执行通过 Docker CLI 创建一次性短生命周期容器（代码通过标准输入传给 `python -B -`，**从不拼入 shell 命令行**）：

| 控制项 | 实现 |
| --- | --- |
| 默认关闭 | `app.sandbox.enabled=false`，未显式开启不启动任何进程 |
| 网络隔离 | `--network none`，容器无外网/内网访问能力 |
| 文件系统 | `--read-only` 根文件系统只读 + `/tmp` 内存盘 `nosuid,nodev,noexec,size=32m` |
| 权限收敛 | `--cap-drop ALL`、`--security-opt no-new-privileges`、`--user 65532:65532`（非 root） |
| 资源限额 | `--memory`（默认 256m）、`--cpus`（默认 1.0）、`--pids-limit`（默认 64，防 fork 炸弹） |
| 超时清理 | 超时后 `destroy` + `docker rm -f <唯一容器名>` 强杀清理，避免客户端断开留下孤儿容器 |
| 输出防洪泛 | stdout / stderr 双线程持续排空 OS 管道，同时只保留配置上限字符（默认每路 16000），防止 OOM 与管道死锁，超限时返回 `stdoutTruncated` / `stderrTruncated=true` |
| 防命令注入 | `List<String>` 直传 `ProcessBuilder`（无 shell 解释），代码只走 stdin；镜像名/内存/CPU 参数做白名单格式校验，禁止以 `-` 开头注入 Docker CLI 参数 |
| 认证与租户 | `/api/sandbox/**` 由 `SecurityConfig` 强制 JWT 认证；后端强制取 `SecurityUtils.currentUserId()`，忽略客户端伪造的 `userId` |
| 限流与并发保护 | 按 `userId` 每分钟限流（默认 20 次/分，超限 HTTP 429 `TOO_MANY_REQUESTS`）+ 全局容器并发信号量（默认 4，满槽 HTTP 429，非阻塞拒绝） |
| 宿主机密钥隔离 | 启动 Docker CLI 子进程前清理环境变量中的 `*_SECRET`、`*_PASSWORD`、`*API_KEY`、`*_TOKEN*`（除常见安全字段外的密码/密钥字段）等敏感项；容器内部本就不透传宿主机环境变量 |

> **运维注意**：通过挂载 `/var/run/docker.sock`（或 Windows `//./pipe/docker_engine`）让后端容器调用宿主 Docker 时，Docker socket 本身权限极高。因此沙箱默认关闭，且生产启用应只面向受信部署，并保留按用户限流与并发上限。

## 2. 启用方式

1. 确保宿主机 Docker Engine / Docker Desktop 已启动，并拉取镜像（离线环境可提前推送内网镜像）：

```bash
docker pull python:3.12-alpine
```

2. 为后端进程设置环境变量（Spring Boot 宽松绑定，无需改动受管 `application.yml`）：

```env
APP_SANDBOX_ENABLED=true
APP_SANDBOX_IMAGE=python:3.12-alpine
APP_SANDBOX_TIMEOUTSECONDS=10
APP_SANDBOX_MAXTIMEOUTSECONDS=30
APP_SANDBOX_MAXCONCURRENTCONTAINERS=4
APP_SANDBOX_RATELIMITPERMINUTE=20
```

> 若在自定义 Docker 容器内运行后端，请确认容器内安装了 `docker` CLI，并挂载 Docker socket 后重启后端；`GET /api/sandbox/status` 可直接查看 `enabled` 与 `dockerAvailable` 的实际探测结果。

## 3. 配置参数（`app.sandbox.*`）

| 属性 | 默认值 | 说明（setter 内置合理上下界钳制） |
| --- | --- | --- |
| `enabled` | `false` | 总开关 |
| `image` | `python:3.12-alpine` | Python 镜像引用，只允许安全引用字符 |
| `docker-executable` | `docker` | Docker CLI 名称或绝对路径（仅管理员配置） |
| `timeout-seconds` | `10` | 默认超时秒数（1～120） |
| `max-timeout-seconds` | `30` | 单次请求可指定超时上限（超过自动向下钳制） |
| `max-code-chars` | `20000` | 单次代码最大字符数（超出返回 400） |
| `max-output-chars` | `16000` | stdout / stderr 各自返回的最大字符数 |
| `max-concurrent-containers` | `4` | 单实例全局并发容器数上限（1～32） |
| `rate-limit-per-minute` | `20` | 每用户每分钟执行次数上限（1～600） |
| `memory-limit` | `256m` | 容器内存限制（如 `256m`、`1g`） |
| `cpu-limit` | `1.0` | 容器 CPU 配额 |
| `pids-limit` | `64` | 容器最大进程数（防 fork 炸弹） |

## 4. REST 接口契约

### `GET /api/sandbox/status`（需 JWT）

```json
{
  "code": 200,
  "message": "OK",
  "data": {
    "enabled": false,
    "dockerAvailable": false,
    "language": "python",
    "maxCodeChars": 20000,
    "maxTimeoutSeconds": 30,
    "maxConcurrentContainers": 4,
    "rateLimitPerMinute": 20
  }
}
```

### `POST /api/sandbox/run`（需 JWT）

请求体（`userId` 不需要也不允许生效，后端强制取登录用户）：

```json
{
  "language": "python",
  "code": "print(sum(i * i for i in range(10)))",
  "timeoutSeconds": 5
}
```

成功响应（HTTP 200，`data.status` 表示执行结果）：

```json
{
  "code": 200,
  "message": "OK",
  "data": {
    "success": true,
    "status": "COMPLETED",
    "exitCode": 0,
    "stdout": "285\n",
    "stderr": "",
    "stdoutTruncated": false,
    "stderrTruncated": false,
    "durationMs": 412,
    "message": "执行完成"
  }
}
```

`status` 枚举含义：

| `status` | `success` | 含义 |
| --- | --- | --- |
| `COMPLETED` | `true` | 容器内 Python 正常结束（退出码 0） |
| `FAILED` | `false` | 代码语法/运行时异常导致非零退出码，详情见 `stderr` |
| `TIMEOUT` | `false` | 超过超时上限，容器已强制清理，保留超时前已产生的部分输出 |
| `DISABLED` | `false` | 沙箱未启用（未执行任何代码、不消耗执行配额） |
| `DOCKER_UNAVAILABLE` | `false` | Docker CLI 或守护进程不可用（未进入用户代码执行） |

错误响应（统一 `GlobalExceptionHandler` `Result.fail` 格式）：

- `400 BAD_REQUEST`：空代码、超长代码、非 Python 语言、空请求体；
- `401 UNAUTHORIZED`：未登录或登录态无效；
- `429 TOO_MANY_REQUESTS`：触发用户每分钟限流或全局并发槽已满。

## 5. 后续接入演进点

- **Agent 工具接入**：后端只读 SQL 与 MCP 之外，可新增内置工具 `executeSandboxPython`，通过 `ToolContextHolder.currentUserId()` 调 `SandboxExecutionService.runCode(...)`；默认标记为高风险工具（接入 HITL 审批策略），并写入 `tool_source=SANDBOX` 工具日志。
- **观测**：指标 `agent.sandbox.executions{status=...}` 与 `agent.sandbox.duration{status=...}` 已内置，可直接接入 Grafana。

## 6. 作为 Agent 内置工具调用（executeSandboxPython）

后端已提供可选内置工具 `executeSandboxPython(code, timeoutSeconds?)`（`com.agent.platform.tool.SandboxAgentTools`）：

- **工具级 opt-in**：仅当 Agent 的 `enabledTools`（内置工具复选框“沙箱 Python 执行”）显式勾选 `executeSandboxPython` 时才会暴露给模型；新建 Agent 默认不启用。
- **HITL 人工审批**：在 Agent 编辑页「人工审批 HITL」勾选 `沙箱代码执行前需审批 (executeSandboxPython)`（`approvalTools` 加入 `executeSandboxPython`），每次沙箱运行都会先经 `ObservableToolCallback` 走人工审批流程，并记录工具审计与 SSE 事件。
- **租户归属安全**：执行时使用的 `userId` 仅从 `ToolContextHolder`（当前回合已认证用户）或 `SecurityContextHolder` 解析，**不接受模型传入的 `userId` 参数**，防止跨用户滥用配额与限流。
- **故障安全返回**：沙箱关闭（`DISABLED`）、Docker 不可用（`DOCKER_UNAVAILABLE`）、超时（`TIMEOUT`）、执行失败（`FAILED`）和限流（HTTP 429）都会以清晰说明文本返回给模型，不会导致整个对话 SSE 中断，也不会向模型泄露 JDBC URL / 内网 IP / 堆栈细节。
- **Checkpoint 恢复**：沙箱代码属于非幂等副作用执行，刻意不加入 `AgentCheckpointService.RESUMABLE_TOOLS` 跨进程延迟重放白名单，避免同一脚本被意外重复执行。

## 7. Docker Compose 部署下启用沙箱

沙箱默认关闭，Compose 编排通过**可选覆盖文件** `docker-compose.sandbox.yml` 显式叠加，不修改默认 `docker-compose.yml`。

### 7.1 叠加命令

```bash
# 基础编排 + 沙箱覆盖（沙箱开关默认 false，未在 .env 置 APP_SANDBOX_ENABLED=true 时不启动）
docker compose -f docker-compose.yml -f docker-compose.sandbox.yml up -d --build

# 等价的一键脚本入口（自动叠加沙箱覆盖文件）
powershell -ExecutionPolicy Bypass -File ops/dev.ps1 -Action up -Sandbox
```

### 7.2 前置条件

- 后端镜像（含 `Dockerfile` 与预编译 `Dockerfile.prebuilt`）已在运行阶段通过 `apk add --no-cache docker-cli` 装入**最小 Docker 客户端**（不含 dockerd 引擎）；容器内通过子进程调用 `docker` CLI，经挂载的宿主机 socket 拉起一次性沙箱容器。
- 宿主机 Docker Engine / Docker Desktop 已启动，并提前拉取沙箱镜像：`docker pull python:3.12-alpine`。
- 后端容器需要能访问挂载进来的 Docker socket：Linux 宿主默认 socket 为 `root:docker 660`。`docker-compose.sandbox.yml` 已支持通过 `group_add` 附加属组：在 `.env` 中把 `DOCKER_GID` 设为 `stat -c '%g' /var/run/docker.sock` 的输出（如 `989`），即可让容器内非 root `app` 进程获得 socket 组访问权限；也可改用 ACL 授权。Docker Desktop（Windows / Mac，Linux 容器模式）由桌面端在 Linux 虚拟机内代理 `/var/run/docker.sock`，同一路径映射可用。

### 7.3 环境变量（Spring 宽松绑定，对应 `app.sandbox.*`）

| 环境变量 | 默认值 | 对应属性 | 说明 |
| --- | --- | --- | --- |
| `APP_SANDBOX_ENABLED` | `false` | `enabled` | 总开关，必须显式置 `true` 才启用 |
| `APP_SANDBOX_IMAGE` | `python:3.12-alpine` | `image` | 沙箱一次性容器镜像引用 |
| `APP_SANDBOX_TIMEOUT_SECONDS` | `10` | `timeout-seconds` | 默认超时秒数 |
| `APP_SANDBOX_MAX_TIMEOUT_SECONDS` | `30` | `max-timeout-seconds` | 单次请求超时上限 |
| `APP_SANDBOX_MEMORY_LIMIT` | `256m` | `memory-limit` | 单容器内存限额 |
| `APP_SANDBOX_CPU_LIMIT` | `1.0` | `cpu-limit` | 单容器 CPU 配额 |
| `APP_SANDBOX_PIDS_LIMIT` | `64` | `pids-limit` | 单容器最大进程数 |
| `APP_SANDBOX_MAX_CONCURRENT_CONTAINERS` | `4` | `max-concurrent-containers` | 全局并发容器上限 |
| `APP_SANDBOX_RATE_LIMIT_PER_MINUTE` | `20` | `rate-limit-per-minute` | 每用户每分钟限流次数 |

### 7.4 安全代价与加固建议

- **挂载 Docker socket 等价于授予后端容器宿主机 root 控制权**：拿到后端容器命令执行能力的主体可借 socket 操纵宿主机全部容器与镜像。该覆盖只面向受信内网部署，不要在不可信多租户环境叠加。
- 保留后端内置的按用户限流、全局并发信号量与沙箱容器硬化（`--network none`、`--read-only`、`--cap-drop ALL`、`no-new-privileges`、非 root `65532:65532`）；不要为沙箱容器额外放权。
- 沙箱镜像固定为受控 Python 镜像，避免在开放场景允许任意镜像引用。
- 生产环境建议配合 `docker-compose.prod.yml` 的强密钥校验，并通过反向代理 / 网络策略收敛后端暴露面。

### 7.5 故障排查

- `GET /api/sandbox/status`（需 JWT）查看 `enabled` 与 `dockerAvailable` 实时探测结果。
- `dockerAvailable=false` 依次排查：后端容器内是否存在 `docker` CLI（镜像是否基于含 `docker-cli` 的构建产物）、`/var/run/docker.sock` 是否挂载且可访问、socket 属主/组权限是否允许后端运行用户、宿主机 Docker Engine 是否在线。
- 执行返回 `DOCKER_UNAVAILABLE` 表示 CLI 或守护进程不可用，未进入用户代码执行；返回 `TIMEOUT` 表示沙箱容器已被超时强杀清理。
- 后端日志检索 `sandbox` / `DOCKER_UNAVAILABLE` 可定位 CLI 启动失败与清理异常。
