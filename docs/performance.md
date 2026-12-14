# 性能工程、高可用容错与基准测试报告（Performance & Resilience）

本文档记录 Agent Platform 在 **多级缓存、防缓存击穿、熔断降级、MySQL 索引覆盖下推** 方面的工程优化与 Java 21 实测基准数据。全部结果均可通过 `cd backend && mvn test` 直接复现。

---

## 1. 核心计算路径微基准实测（Java 21）

测试源码：[`CoreEngineMicroBenchmarkTest.java`](../backend/src/test/java/com/agent/platform/common/CoreEngineMicroBenchmarkTest.java)（预热后单线程顺序采样，覆盖安全护栏与排序热路径）：

| 核心引擎模块 | 实测吞吐量 | P50 延迟 | P99 延迟 | 工程意义 |
| :--- | :---: | :---: | :---: | :--- |
| **`SafeSqlValidator`**（JSqlParser 5.2 AST 解析 + 多租户行级重写 + 限流） | **777 ops/s** | 1.21 ms | 2.76 ms | 相比 SQL 执行与 LLM 耗时（秒级）几乎零感知，实现 AST 级零误判隔离 |
| **`SafeMathEvaluator`**（手写递归下降解析器） | **190,761 ops/s** | 3.6 µs | 27.1 µs | 彻底替代 SpEL 消除 RCE 的同时保持微秒级计算性能 |
| **`HybridSearchFusion`**（30 路候选 RRF 融合 Top-10） | **74,203 ops/s** | 10.1 µs | 57.4 µs | 内存级融合开销可忽略，瓶颈完全收敛于外部检索 IO |
| **`CryptoUtil`**（AES-256-GCM 加密 + 解密完整往返） | **15,840 ops/s** | 39.1 µs | 408.7 µs | 每次加密独立 12B 随机 IV + 128-bit 认证标签，安全无性能顾虑 |

---

## 2. L1/L2 多级缓存与 Single-Flight 防缓存击穿实测

源码实现：[`QwenEmbeddingService.java`](../backend/src/main/java/com/agent/platform/service/QwenEmbeddingService.java) · 验证单测：[`QwenEmbeddingResilienceTest.java`](../backend/src/test/java/com/agent/platform/service/QwenEmbeddingResilienceTest.java)

- **L1 Caffeine 本地缓存**（`max=2000, TTL=10m`）：高频重复语义查询直接亚毫秒命中，省去 Redis 网络 RTT。
- **L2 Redis 分布式缓存**（`TTL=24h, SHA-256 key`）：多实例共享向量缓存，命中后自动回填 L1。
- **Single-Flight 请求合并（防缓存击穿）**：基于 `ConcurrentHashMap<String, CompletableFuture>` 对冷缓存高并发查询做合并。
  - **并发验证结果**：50 线程同时请求同一冷查询，仅触发 **1 次** 上游 Embedding API 调用（**上游调用量与费用降低 98%**），全部 50 线程复用同一向量结果；后续查询直接命中 L1 Caffeine 且零 Redis 交互。
- **客户端连接池复用**：[`DynamicChatModelFactory.java`](../backend/src/main/java/com/agent/platform/service/DynamicChatModelFactory.java) 使用有界 Caffeine 缓存（`max=128, expireAfterAccess=30m`）按 `(providerId, baseUrl, path, keyDigest, model, temperature)` 复用已构建的 `ChatClient`，配置变更时因密钥/URL 摘要变化自动失效，零脏凭证风险。

---

## 3. Resilience4j 熔断降级与指数退避重试

源码配置：[`ResilienceConfig.java`](../backend/src/main/java/com/agent/platform/config/ResilienceConfig.java) · 验证单测：[`QwenRerankCircuitBreakerTest.java`](../backend/src/test/java/com/agent/platform/service/QwenRerankCircuitBreakerTest.java)

| 目标服务 | 保护策略 | 关键参数 | 故障降级表现 |
| :--- | :--- | :--- | :--- |
| **`QwenRerankService`**（`gte-rerank-v2`） | **CircuitBreaker**（计数滑动窗口） | 窗口 10 次、最小样本 5 次、失败率 ≥ 50% 跳闸、OPEN 保持 30s、HALF_OPEN 探针 3 次 | 熔断开启后 **0–1 ms 快速降级**回 Stage-1 Hybrid RRF（避免每次等待 10s 超时打满线程池），状态实时暴露于 `/api/health` 与 Prometheus |
| **`QwenEmbeddingService`**（`text-embedding-v4`） | **Exponential Random Backoff Retry** | 最多 3 次、初始 250ms × 2.0（±25% Jitter）、仅重试 `429 / 5xx / 网络异常` | 瞬态抖动自动恢复，确定性 `4xx / BusinessException` 零无效重试 |

---

## 4. MySQL 覆盖索引与聚合下推优化

迁移脚本：[`V4__observability_covering_indexes.sql`](../backend/src/main/resources/db/migration/V4__observability_covering_indexes.sql) · 服务实现：[`ToolLogService.java`](../backend/src/main/java/com/agent/platform/service/ToolLogService.java)

- **原实现瓶颈**：审计大盘 `/api/logs/stats` 曾分别拉取最多 1,000 行 `ai_tool_log` 与 `ai_message`（含大体积 `LONGTEXT` 文本字段 `content`、`tool_result`）进 JVM 堆内存做 Stream 聚合，不仅结果受限于前 1,000 条，还带来不必要的网络传输与 GC 压力。
- **优化方案**：
  1. 在 Flyway V4 中为 `ai_tool_log` 与 `ai_message` 新增 3 组联合覆盖索引（`idx_tool_log_user_stats`、`idx_tool_log_backfill`、`idx_msg_user_role_tokens`）。
  2. 将统计逻辑下推至 MySQL 聚合查询（`COUNT / SUM / AVG / GROUP BY`），做到**零 `LONGTEXT` 回表与堆内存反序列化**，并获取全历史精确 KPI 统计。
