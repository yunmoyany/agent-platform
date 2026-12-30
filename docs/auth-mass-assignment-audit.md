# 认证与账号安全审计：批量赋值提权 / 改密 / IDOR

## 背景

本轮对注册、登录、个人资料与密码相关接口做越权与批量赋值（Mass Assignment）专项核查，
覆盖请求绑定类型、默认角色/状态强制、密码校验与强度、用户枚举、个人资料归属以及接口鉴权覆盖。
审计基线为当前 main（`8e05d3c7e`），新增回归测试位于 `backend/src/test/java/com/agent/platform/authguard/`。

## 接口清单与鉴权方式

| 端点 | 方法 | 鉴权 | 请求体类型 | 归属取值 |
| --- | --- | --- | --- | --- |
| `/api/auth/register` | POST | permitAll | DTO `RegisterReq{username,password,nickname}` | 不涉及 |
| `/api/auth/login` | POST | permitAll | DTO `LoginReq{username,password}` | 不涉及 |
| `/api/auth/logout` | POST | 已认证 | 无 body | `SecurityContext` 的 `AuthUser.jti` |
| `/api/auth/me` | GET | 已认证 | 无 body | `SecurityUtils.currentUserId()` |

- 鉴权规则（`security/SecurityConfig.java`，只读核对，未改动）：`permitAll` 仅包含
  `/api/health`、`/api/auth/login`、`/api/auth/register`、`/api/mcp-builtin/rpc`、
  swagger/OpenAPI、`/actuator/health`、`/actuator/prometheus`；其余 `anyRequest().authenticated()`。
  `/api/auth/me`、`/api/auth/logout` 不在匿名放行清单内。
- 角色判定：JWT claim `role` 为字符串；`JwtAuthFilter` 据此构造 `ROLE_<role>` 权限；
  代码内未使用 `@PreAuthorize`，当前也没有基于角色区分的管理端接口。
- 实体清单（`entity/SysUser.java`）：`id / username / passwordHash / nickname / role /
  createdTime / updatedTime`，不存在 `status / isAdmin / roleId / enabled / password` 等可写特权字段。

## 核查结论（按攻击向量）

### 1. 注册批量赋值提权 —— 未发现可利用漏洞

- Controller 绑定目标是窄 DTO `RegisterReq`，只暴露 `username/password/nickname`；
  请求体中多出的 `role / roleId / isAdmin / status / id` 等字段不会绑定到 DTO，
  更不会进入 `SysUser` 实体（Service 仅接收三个原始参数）。
- `AuthService.register` 显式 `user.setRole("USER")`，新用户角色强制为普通用户；
  口令经 `PasswordEncoder`（BCrypt）编码落库；主键由数据库自增回填；昵称缺省回退规范化用户名。
- 库表默认值 `role VARCHAR(32) NOT NULL DEFAULT 'USER'`，与 Service 强制值双保险；
  不存在“绕过默认禁用/审核状态”的状态字段。
- 回归测试：`AuthRegisterGuardTest` 捕获落库实体断言角色 `USER`、口令编码、主键自增回填、
  昵称回退；并以反射清单锁定实体不存在特权可写字段；`AuthControllerMvcGuardTest` 验证
  注册成功路径服务层只收到白名单字段。

### 2. 修改密码 —— 当前系统不存在改密接口

- 后端全量检索 `changePassword / updatePassword / newPassword / oldPassword / resetPassword`
  无匹配；前端 `stores/auth.js` 也只调用 `login / register / me / logout`，没有改密表单。
- 因此“未验旧密码直接改密”“改密后旧 Token 未处置”在当前版本无对应攻击面，记录为后续演进项：
  - 若新增改密接口，应要求 `oldPassword` 并以 `PasswordEncoder.matches` 校验，
    目标用户强制取自 `SecurityContext`，不接收 body 中的 `userId`；
  - 改密成功后应吊销当前 JTI（复用 `logout` 的 Redis 黑名单）并视策略强制全量下线；
  - 新密码长度/强度阈值需与既有注册契约（最小 6 位）保持兼容，避免破坏既有测试桩密码。

### 3. 个人资料更新 IDOR —— 未发现可利用漏洞

- 不存在更新昵称/资料的写接口；`/api/auth/me` 为只读查询，目标用户 ID 强制来自
  `SecurityUtils.currentUserId()`，请求体/路径中均无 `userId` 入口。
- 回归测试：`AuthControllerMvcGuardTest#meReturnsCurrentContextUserOnly` 在 SecurityContext
  注入 `userId=7`，断言服务层以 7 查询且响应对应该用户；`anonymousMeIsUnauthorized`
  断言匿名访问返回 401。

### 4. 用户枚举与时序侧信道 —— 既有防护已生效，回归锁定

- 登录失败统一返回 `UNAUTHORIZED / 用户名或密码错误`，用户不存在与密码错误文案、错误码一致。
- 用户不存在时仍对固定占位 BCrypt 哈希执行一次 `matches`，均衡两条路径的响应耗时，
  避免通过耗时探测账号是否存在。
- 回归测试：`AuthLoginEnumerationTest` 锁定两种失败场景文案一致、错误码一致，
  且占位哈希比较被调用。

## 既有前端/测试契约兼容措施

- 未改动注册/登录既有字段与提示文案；既有测试使用的 6 位测试密码（如 `123456`、`admin123`）
  仍满足 `@Size(min=6, max=64)` 校验，未收紧阈值。
- 未修改 `SecurityConfig`、`JwtAuthFilter`、`JwtUtil`、`GlobalExceptionHandler`、
  `SysUser` 实体、`ChatService`、`application.yml` 及前端代码。

## 后续建议（本轮未实施）

- 后续若开放管理端用户管理接口，写路径需按服务层归属/角色校验，并沿用窄 DTO 白名单绑定。
- 可在统一 Jackson 配置层评估开启未知属性失败策略（`FAIL_ON_UNKNOWN_PROPERTIES`），
  作为批量赋值的纵深防御；当前由 DTO 白名单 + Service 显式字段拷贝承担防护。
