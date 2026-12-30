# 第四轮安全红队对抗测试报告（Wave D / redteam-mp-ssrf）：ModelProvider 凭证回显与 baseUrl SSRF 专项

- 分支：`fix/model-provider-ssrf-guard`（基线 main `cecf5f909`，含沙箱红队合入结果）
- 测试包：`backend/src/test/java/com/agent/platform/providerguard/`（独立新增，未修改任何既有测试或放宽既有断言）
- 范围：测试连通性 / 拉取模型列表接口 SSRF（协议、userinfo、重定向绕过）、apiKey 明文/掩码回显与更新保留、异常消息脱敏、系统 Provider 归属空指针、动态模型工厂凭证泄露。
- 约束：未连真实公网/内网 IP（出站用本机回环 11434 桩与 Mockito 桩，正向放行断言直接调 `SafeUrlValidator`）；未 push；未执行 `git gc`；未改 `SafeUrlValidator`/`UnsafeUrlException`/`CryptoUtil`/`SecurityConfig`/`GlobalExceptionHandler`/实体 DDL/`ChatService`/`README.md`/`application.yml`。

## 1. 核查到的业务契约（对齐既有实现，未放宽）

- **apiKey 回显契约**：`ProviderVO` 只返回 `apiKeyMasked`（`CryptoUtil.maskSecret` 掩码：≤8 字符为 `****`，否则 `前4****后4`）与 `hasApiKey` 布尔；**不回传明文、不回传密文**。既有 MCP/Provider 测试均按此契约断言，本轮保持不变。
- **私网 / 本地 Ollama 契约**：`SafeUrlValidator` 仅允许 http/https，拒绝 userinfo、回环、RFC-1918 私网、链路本地、组播、CGNAT 与云元数据地址；OLLAMA 类型豁免仅限回环 / `host.docker.internal` 的 11434 端口。本轮测试**未把私网 IP 整体放行**，也未为局域网 Ollama 扩大豁免范围。
- **更新保留语义**：不传 Key 时保留原密文；传入明文新密钥时正常轮换。
- **鉴权**：`/api/providers/**` 在 `SecurityConfig` 中归入 `anyRequest().authenticated()`，未登录 401 且 Service 不被调用（既有 MVC 契约测试覆盖）。

## 2. 攻击向量与结果总览

| # | 攻击向量 | 基线结果 | 修复后 |
|---|---------|---------|--------|
| 1 | 连通性测试失败消息回显目标 URL / 主机端口 / 上游响应正文 / API Key | **基线可泄露**（见 F1） | PASS |
| 2 | 拉取模型列表失败消息回显上游异常正文 / 主机端口 / API Key | **基线可泄露**（见 F1） | PASS |
| 3 | GET 拉取模型列表跟随 302 重定向到第二目标（绕过初始 URL 护栏） | **基线跟随**（B 桩命中 2 次，见 F3） | PASS（不跟随重定向，B 桩 0 次） |
| 4 | 非 HTTP 协议（file/gopher/ftp）、URL userinfo、元数据/私网/映射 IPv6/十进制回环 | PASS（护栏在出站前拦截） | PASS |
| 5 | 公网 HTTPS 端点被误拦 | PASS（正向放行断言通过） | PASS |
| 6 | 更新时把掩码值（`sk-ab****wxyz`/`****`）当新密钥加密落库 | **基线落库掩码**（见 F2） | PASS（按未修改保留原密文） |
| 7 | 新建时掩码值落库 | **基线落库掩码**（见 F2） | PASS（按空 Key 处理） |
| 8 | VO 暴露明文/密文字段 | PASS（仅 `apiKeyMasked` + `hasApiKey`） | PASS |
| 9 | 系统 Provider（userId 为 null）按 id 解析 NPE | **基线 NPE**（见 F4） | PASS（空指针安全） |
| 10 | 非 OLLAMA 缺 Key 异常消息携带 Bearer/密文前缀 | PASS（友好业务异常，无凭证泄露） | PASS |
| 11 | 工厂层把明文 Key 写进日志 | PASS（`log.debug` 仅记录供应商名/模型/温度，不含 Key） | PASS |

## 3. 确认的真实缺陷与修复

### F1. 连通性测试 / 模型列表拉取失败消息把目标 URL、上游正文与原始异常明细回传前端

- **现象（基线失败证据）**：
  - `ProviderConnectivityErrorLeakRedteamTest.connectivityFailureMustNotEchoUrlHostBodyOrKey` ——
    错误消息为 `连通性测试失败 (http://localhost:11434/v1/chat/completions): 500 Internal Server Error: "internal failure token=leak-marker-9f31"`，同时回显主机名、端口、请求路径与上游响应正文标记。
  - `ProviderConnectivityErrorLeakRedteamTest.fetchModelsFailureMustNotEchoUrlHostBodyOrKey` ——
    模型列表 catch 分支把 `lastErr.getMessage()` 原样拼进 `BusinessException`，同样带上游 500 正文标记。
  - `BusinessException` 由全局处理器直接回传 message，未经过脱敏，内部主机/路径/凭证可经错误消息外泄。
- **生产位置**：`backend/src/main/java/com/agent/platform/service/ModelProviderService.java`（`testConnectivity` / `fetchRemoteModels` catch 分支）
- **修复**：两个失败分支改为固定的开发者友好文案；上游明细仅写入服务端 `warn` 日志（`e.toString()`），不进入返回前端的 message；message 不再拼接目标 URL、请求路径或上游响应正文。

### F2. 前端回传掩码值被当作新 API Key 加密落库，导致后续调模型全挂

- **现象（基线失败证据）**：
  - `ProviderCredentialMaskRetentionRedteamTest.updateMaskedKeyPreservesStoredCiphertext` / `updateStarMaskPreservesStoredCiphertext` ——
    `NeverWantedButInvoked: cryptoUtil.encrypt(...) with arguments: [****]` / `[sk-ab****wxyz]`，掩码被加密落库。
  - `createMaskedKeyTreatedAsBlank` —— 新建时掩码同样被加密落库。
- **生产位置**：`ModelProviderService.applyFields`
- **修复**：提交值包含 `****`（与 `maskSecret` 输出形态一致）时判定为“未修改”：更新路径保留原密文，新建路径置空 Key；只有明文新密钥才加密轮换。与 MCP Header 掩码保留约定一致。

### F3. 模型列表拉取（GET）默认跟随 302 重定向，可绕过初始 URL SSRF 护栏

- **现象（基线失败证据）**：`ProviderRedirectBypassRedteamTest.fetchModelsMustNotFollowRedirectToSecondTarget` ——
  A 桩（11434）对 `/v1/models`、`/models` 返回 302 跳到 B 桩（回环临时端口），基线 B 桩命中 **2 次**。SSRF 护栏只在初始 URL 上执行，跟随重定向会把已校验端点带到回环/内网目标。
- **生产位置**：`ModelProviderService` 两个出站 `RestClient` 的 `SimpleClientHttpRequestFactory`
- **修复**：新增私有 `NoFollowRedirectsRequestFactory`（覆盖 `prepareConnection`，`connection.setInstanceFollowRedirects(false)`），连通性测试与模型列表拉取两个出站客户端均不跟随重定向；修复后 B 桩命中 **0 次**。

### F4. 系统 Provider `userId` 为 null 时按 id 解析空指针崩溃

- **现象（基线失败证据）**：`ProviderSystemProviderNullSafetyRedteamTest.resolveSystemProviderWithNullUserIdMustNotNpe` ——
  `NullPointerException: Cannot invoke "java.lang.Long.equals(Object)" because the return value of "AiModelProvider.getUserId()" is null`。
- **生产位置**：`ModelProviderService.resolveProvider`（`requireAccessible` 写权限分支同样做空指针防护）
- **修复**：归属比较改为 `p.getUserId() != null && p.getUserId().equals(userId)`，系统预置行（`isSystem=1`）不因 userId 为 null 触发 NPE；他人私有 Provider 仍不可按 id 解析。

## 4. 未发现 Bug 的板块（基线即抵抗住）

- **VO 凭证隔离**：响应模型字段不含 `apiKey`/`apiKeyEnc`/secret 字段，仅掩码 + `hasApiKey`。
- **IDOR**：私有 Provider 的测试/修改/删除/解析均先做归属校验，越权在解密 Key、出站请求之前拒绝（既有 `ModelProviderIdorReproTest`/`ModelProviderIdorFixTest` 保持全绿）。
- **协议与目标拦截**：`file:`/`gopher:`/`ftp:`、userinfo、云元数据 `169.254.169.254`/`100.100.100.200`、RFC-1918、IPv4-mapped IPv6、十进制数字回环字面量均在出站前被 `SafeUrlValidator` 拒绝。
- **工厂层凭证**：`DynamicChatModelFactory` 缓存 Key 只存 Key 的 SHA-256 摘要；`log.debug` 不打印 Key；非 OLLAMA 缺 Key 抛友好业务异常，消息不含 `Bearer`/密文前缀。
- **未捕获异常兜底**：`CryptoUtil` 解密失败抛 `IllegalStateException`，由全局 `Exception` 处理器返回固定文案 + TraceId，不回显堆栈/原始消息（`CryptoUtil` 属禁改文件，仅记录观察）。

## 5. 只读观察项（未改动，交主协调）

- **`CryptoUtil` 解密回退**：无前缀密文按明文原样返回；解密失败抛 `IllegalStateException("Decryption failed", e)`。当前由全局兜底处理器固定文案，未直接外泄；如需在 Provider 层把损坏密文降级为“未配置 Key”而非 500，属 `CryptoUtil`/Service 后续评估项，本轮未改 `CryptoUtil`。
- **持久化行二次校验**：`DynamicChatModelFactory` 直接使用入库 `baseUrl`；正常保存/更新路径已在 `applyFields`/`testConnectivity` 前过护栏。历史遗留脏数据如需在构造客户端时 fail-closed 二次校验，可作为后续纵深防御项评估（本轮未改动工厂）。

## 6. 生产文件改动清单

| 文件 | 改动 |
|------|------|
| `backend/src/main/java/com/agent/platform/service/ModelProviderService.java` | 失败分支改为固定友好文案、不再回显 URL/上游正文；新增不跟随重定向的请求工厂（连通性 + 模型列表两处出站）；掩码值按未修改保留原密文；系统 Provider userId 空指针安全（+41/-13，构造器签名未变） |

未改动：`ModelProviderController` 契约、`DynamicChatModelFactory`、`AiModelProvider` 实体、既有测试、`SafeUrlValidator`/`UnsafeUrlException`/`CryptoUtil`/`SecurityConfig`/`GlobalExceptionHandler`/`ChatService`/配置文件。

## 7. 测试统计

- 红队新增包 `providerguard`：**16 个用例，0 失败，0 错误**
  - `ProviderConnectivityErrorLeakRedteamTest` 2
  - `ProviderCredentialMaskRetentionRedteamTest` 6
  - `ProviderRedirectBypassRedteamTest` 1
  - `ProviderSsrfEntryGuardRedteamTest` 3
  - `ProviderSystemProviderNullSafetyRedteamTest` 2
  - `DynamicChatModelFactoryGuardRedteamTest` 2
- 既有 Provider / SSRF / MCP 凭证相关测试：**67 个用例，0 失败，0 错误**
  - `ModelProviderControllerMvcContractTest` 11、`ModelProviderIdorReproTest` 1、`ModelProviderIdorFixTest` 1、`SsrfGuardReproTest` 5、`SafeUrlSecurityFixTest` 5、`SafeUrlValidatorTest` 2、`UrlGuardWhitelistHardeningTest` 5、`McpHeaderGuardTest` 8、`McpServerControllerMvcContractTest` 11、`McpServerCredentialMaskingTest` 6、`McpTransportReproTest` 1、`McpClientServiceFixTest` 4、`McpPoolGovernanceTest` 7
- 后端全量 `mvn test`：**535 个用例，0 失败，0 错误，0 跳过**（BUILD SUCCESS）。
