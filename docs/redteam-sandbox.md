# 第三轮安全红队对抗测试报告（Wave C / redteam-sbx）：Docker 沙箱专项

- 分支：`test/redteam-sbx`（基线 main `09eaa875`，含 `feat/code-sandbox` 与 `feat/sandbox-agent-tool`）
- 测试包：`backend/src/test/java/com/agent/platform/redteamsbx/`（独立新增，未修改任何既有测试或放宽既有断言）
- 范围：stdout/stderr 内存洪泛、超时/慢输出清理、CLI 与配置注入、工具身份与租户隔离、限流与并发槽逃逸
- 约束：未连接真实 Docker daemon / MySQL / Redis；未 push；未执行 `git gc`；未改 `README.md`、主智能体 untracked 文件、`GlobalExceptionHandler`/`SafeUrlValidator` 白名单逻辑。

## 1. 攻击向量与结果总览

| # | 攻击向量 | 基线结果 | 修复后 |
|---|---------|---------|--------|
| 1 | stdout/stderr 洪泛：进程吐 ~20 万字符 + emoji，校验是否先无界累积再截断 | PASS（排空线程有界累积、达到上限后只计数并继续排空到 EOF，无 OOM/管道死锁） | PASS |
| 2 | 超时：`timeoutSeconds = MAX_VALUE / 0 / 负数 / null` 钳制 | PASS（null/≤0 回落默认值，MIN 1、MAX 上限钳制） | PASS |
| 3 | 超时后清理：`destroy` 无效时是否强杀 + `docker rm -f <唯一容器名>` | PASS（`destroy` → 失效则 `destroyForcibly()`，并对精确容器名执行 `rm -f`） | PASS |
| 4 | 慢输出/管道塞满：排空线程是否持续读取避免死锁 | PASS（排空线程读至 EOF，既有洪泛用例验证 bytesRead == totalLength） | PASS |
| 5 | 代码注入进入 argv：伪 flag `-v /var/run/docker.sock:...`、`--privileged`、shell 命令替换 | PASS（代码仅经 stdin 传输；argv 不含代码片段、挂载 flag、socket 路径） | PASS |
| 6 | 镜像/内存/CPU 配置白名单 | PASS（含空格、分号、flag 字符的非法值被拒绝，不起任何进程） | 加固（见 F2） |
| 7 | `dockerExecutable` 配置夹带空格/伪 CLI flag | **基线可绕过**（仅校验控制字符，空格与 `-` 开头放行） | PASS |
| 8 | 工具 schema/方法暴露 `userId` 字段给模型 | PASS（schema 与方法签名均无 userId 参数） | PASS |
| 9 | 模型在 JSON 参数塞 `"userId": 2002` 冒用身份 | PASS（仅以 `ToolContextHolder`/安全上下文中的 1001 调沙箱服务，永不采信入参身份） | PASS |
| 10 | 无 Spring `SecurityContext`、仅 `ToolContextHolder` 或两者皆空时崩溃 | PASS（两者皆空返回友好身份提示，不触达沙箱服务；有 Holder 即正常执行） | PASS |
| 11 | 返回文本泄露 JDBC 连接串 / 私网 IP / 宿主机绝对路径 / 堆栈帧 | **基线 COMPLETED/FAILED 分支原样透传 stdout/stderr**（见 F1） | PASS（输出前脱敏） |
| 12 | 限流：同用户高频调用转 429 友好文本，不中断对话 | PASS（服务层 `TOO_MANY_REQUESTS`，工具层包装为友好文本） | PASS |
| 13 | 全局并发槽占满拒绝；引擎抛非预期异常后槽位是否泄漏 | PASS（`try/finally` 释放 Semaphore；异常逃逸后下一次调用仍可拿到槽位） | PASS |

## 2. 确认的真实缺陷与修复

### F1. 沙箱结果文本原样透传，可能把内部连接串 / 私网 IP / 宿主机路径 / 堆栈帧带给模型或用户

- **现象（基线失败证据）**：`SandboxToolIdentityRedteamTest.completedResultMustNotLeakJdbcUrlPrivateIpOrHostAbsolutePath` ——
  `JDBC URL must be masked ==> expected: <false> but was: <true>`。
  工具在 COMPLETED/FAILED 分支把 `r.stdout()` / `r.stderr()` / `r.message()` 直接拼进返回文本；既有脱敏只覆盖异常 catch 分支，正常结果分支未做模式脱敏。
- **生产位置**：`backend/src/main/java/com/agent/platform/tool/SandboxAgentTools.java`
- **修复**：新增 `scrub(...)` 在输出前对结果文本做正则脱敏：JDBC/datasource URL、私网/回环 IPv4（10./172.16-31/192.168/127.）、Windows 绝对路径、Unix 敏感宿主目录路径（home/Users/root/etc/var/usr/app/secret）、Java 堆栈帧，统一替换为 `***MASKED***`。构造返回文本时使用脱敏后的 stdout/stderr/message。

### F2. `dockerExecutable` 配置白名单仅排除控制字符，空格与 `-` 开头的伪 CLI 参数可绕过

- **现象（基线失败证据）**：`SandboxEngineRedteamTest.dangerousMemoryCpuAndExecutableConfigsAreRejectedBeforeSpawning` —— 传入 `dockerExecutable="docker --version"` 时未抛 `BusinessException`。
  该值属管理员配置，但纵深防御上不应夹带空格分隔的额外 flag 或 `-` 开头的选项。
- **生产位置**：`backend/src/main/java/com/agent/platform/service/sandbox/SandboxExecutionService.java#validateRuntimeConfig`
- **修复**：可执行文件配置额外拒绝空白字符（空格/制表符）与 `-` 开头的值，非法时统一抛 `INTERNAL_ERROR`，不启动任何 Docker 进程。

## 3. 未发现 Bug 的板块（基线即抵抗住）

- **排空线程有界**：`drainBounded` 使用有界 `ByteArrayOutputStream`（上限 `maxChars*4+8`），达到上限后停止累加、只累加总字节数并继续读取丢弃，排空到 EOF，不存在“先无界累积到内存再截断”的 OOM 路径。
- **超时钳制与清理**：`resolveTimeout` 对 null/≤0 回落默认值，`Math.max(1, Math.min(max, desired))` 钳制；超时路径必定 `destroy`、必要时 `destroyForcibly()`，并对精确容器名执行 `docker rm -f`；主线程在超时上限附近有限时间内返回 `TIMEOUT`。
- **argv 安全**：代码仅经容器 stdin 写入，不拼入 `docker run` argv；argv 固定携带 `--network none`、`--read-only`、`--cap-drop ALL`、`no-new-privileges`、非 root uid/gid、pids/内存/CPU 上限。
- **并发槽释放**：Semaphore 在 `try/finally` 中释放，引擎启动抛 `RuntimeException` 逃逸后槽位仍被回收，后续调用不会永久拿不到并发槽。
- **身份隔离**：工具 schema 与方法签名均不含 userId；身份只来自 `ToolContextHolder` 或 `SecurityUtils`，不采信模型入参；双上下文皆空时优雅降级。

## 4. 生产文件改动清单

| 文件 | 改动 |
|------|------|
| `backend/src/main/java/com/agent/platform/tool/SandboxAgentTools.java` | 新增 5 条脱敏正则与 `scrub(...)`；COMPLETED/FAILED 结果文本输出前脱敏（+45/-5，构造器签名未变） |
| `backend/src/main/java/com/agent/platform/service/sandbox/SandboxExecutionService.java` | `validateRuntimeConfig` 收紧 `dockerExecutable` 白名单（+6/-1，构造器签名未变） |

未改动：`SandboxController` 契约、`SandboxProperties`、`SandboxRunResult`/`SandboxStatusView`、既有测试、`GlobalExceptionHandler`/`SafeUrlValidator`。

## 5. 测试统计

- 红队新增包 `redteamsbx`：**12 个用例，0 失败，0 错误**
  - `SandboxEngineRedteamTest` 7
  - `SandboxToolIdentityRedteamTest` 5
- 既有沙箱相关测试：**29 个用例，0 失败，0 错误**
  - `SandboxExecutionServiceTest` 12、`SandboxControllerTest` 5、`SandboxAgentToolsTest` 8、`SandboxSpringWiringTest` 2、`ChatServiceSandboxToolWiringTest` 2
- 后端全量 `mvn test`：**437 个用例，0 失败，0 错误，0 跳过**（BUILD SUCCESS）

## 6. 备注

- 基线阶段另有 3 处失败为测试桩/断言假设问题（`maxOutputChars` 下限钳制 1024、清理进程桩误挂成挂起进程、全局启动异常被探测 catch 吞掉），已在红队测试内修正，不属于生产缺陷。
- 脱敏正则聚焦内部泄漏特征；容器内 Python 正常输出的普通文本（合法 IP 样例、普通路径字样）不在本次拦截范围。
