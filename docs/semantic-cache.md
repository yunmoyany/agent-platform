# 语义响应缓存（Semantic Response Cache）设计说明

> 对应 README「演进路线（Next Horizon）」第 3 项：基于向量相似度的 Semantic Response Cache，用于加速 RAG 检索，避免重复 query 或语义等价 query 重复执行「向量召回 + 词法召回 + 精排」管道。
>
> 源码：[`SemanticSearchCache.java`](../backend/src/main/java/com/agent/platform/service/SemanticSearchCache.java) · 单测：[`SemanticSearchCacheTest.java`](../backend/src/test/java/com/agent/platform/service/SemanticSearchCacheTest.java)

---

## 1. 背景与目标

RAG 一次检索的成本集中在：Embedding 向量化、Qdrant HNSW 向量召回、MySQL 词法召回、RRF 融合、gte-rerank 精排。同一用户在 TTL 窗口内反复提问（原样重复、换词复述、同义改写）时，结果集通常完全一致，重复跑整条管道属于纯开销。

本组件在检索主入口前增加一层**本地内存语义缓存**，目标：

- **重复 / 语义等价 query 直接返回缓存结果**，跳过整条混合检索 + 精排管道；
- **租户硬隔离**：不同用户、不同知识库范围、不同检索参数之间绝不串结果；
- **零侵入、零故障耦合**：Embedding 不可用、向量异常、内部错误一律降级为 miss 放行主流程，绝不因缓存导致检索失败；
- **有界内存**：全局条目数与单桶条目数双重上限，TTL 自动过期，防止无界 OOM。

## 2. 公开 API

组件为独立 Spring Bean（`@Component`），不修改任何既有 Service / 配置文件。

```java
public class SemanticSearchCache {

    /** 命中结果：hits 为防御性快照；similarity 为余弦相似度（精确文本命中 = 1.0）；cachedQuery 为缓存条目原始 query（仅日志/诊断用） */
    public record CacheLookup(List<HybridSearchFusion.FusedHit> hits, double similarity, String cachedQuery) {}

    /** 缓存查询：命中返回 Optional.of(CacheLookup)；miss / bypass 返回 Optional.empty()（调用方继续走真实管道） */
    public Optional<CacheLookup> lookup(Long userId, List<Long> kbIds, String query,
                                         int topK, double scoreThreshold, String mode);

    /** 写入缓存；Embedding 失败时退化为仅支持精确文本命中的条目，任何内部失败静默降级只记日志 */
    public void put(Long userId, List<Long> kbIds, String query, int topK, double scoreThreshold, String mode,
                    List<HybridSearchFusion.FusedHit> hits);

    /** 清除指定用户的全部缓存桶 */
    public void invalidateUser(Long userId);

    /** 清除与指定 KB 相关的桶：该用户的 ALL（未过滤）桶 + 包含该 kbId 的具体列表桶 */
    public void invalidateKb(Long userId, Long kbId);

    /** 清空全部缓存 */
    public void clearAll();
}
```

`lookup` 与 `put` 的参数与 `KnowledgeBaseService.search(...)` 签名一一对应，便于直接接入。

## 3. 分桶隔离（Scope Key）

缓存结果只能在**完全相同的分桶维度**内共享。分桶键 `ScopeKey` 严格包含：

| 维度 | 归一化规则 | 隔离理由 |
| :--- | :--- | :--- |
| `userId` | 原样使用，**租户硬隔离** | 不同 userId 永远不可能命中彼此的缓存，哪怕 query 文本与向量完全相同 |
| `kbIds` | `null` / 空列表 → 独立的 `ALL` 桶；具体 ID 列表 → 过滤 null、去重、排序后归一 | ALL（用户全部 KB / 不过滤）与具体 KB 列表是不同范围；列表入参顺序不同不拆桶 |
| `topK` | 原样使用 | Top-K 不同，返回条数与排序不同 |
| `scoreThreshold` | 四舍五入到 4 位小数后入键 | 分数阈值不同，过滤口径不同 |
| `mode` | `null` / 空白 → 默认 `HYBRID_RERANK`；否则 `trim().toUpperCase()` | `VECTOR` / `KEYWORD` / `HYBRID` / `HYBRID_RERANK` 结果不同，绝不混用（与 `KnowledgeBaseService.search` 的归一化逻辑保持一致） |

> **ALL 桶的脏缓存风险**：用户新增 / 删除 KB 后，ALL 桶覆盖的语料范围发生变化。ALL 桶结果在 TTL 内短期允许缓存；文档上传 / 删除 / 重试后通过 `invalidateKb(userId, kbId)` 精确清除 ALL 桶与相关具体桶（见第 6 节）。

## 4. 匹配流程

`lookup` 按以下顺序判定，任一步未命中即继续下一步：

1. **开关 / 入参守卫**：`enabled=false`、`userId=null`、query 空白 → 记 `bypass`，直接返回空。
2. **桶内精确文本短路**：`query.trim().toLowerCase(Locale.ROOT)` 与桶内条目归一化文本比对，相同即命中——**零 Embedding 调用**，省一次向量请求。
3. **语义相似度匹配**：调用 `QwenEmbeddingService.embedQuery(query)` 取查询向量，与桶内每个条目向量算**余弦相似度**，取相似度最高者；`cosine >= similarityThreshold`（默认 `0.96`）才命中。
4. **Embedding 失败降级**：向量化抛异常（未配置 API Key、上游 429/5xx、网络异常等）→ `try/catch` 记 debug 日志，按 miss 放行，**不上抛异常**。

余弦相似度安全边界：

- 任一向量为 `null`、两向量维度不一致 → 返回 `0`，安全跳过；
- 全零向量（范数为 0）→ 返回 `0`，不抛除零异常；
- 命中结果**保留原检索 score / rrfScore**，缓存侧的相似度分数仅放在 `CacheLookup.similarity` 中用于观测，**绝不写回 FusedHit**，避免与 RRF / 展示分混淆。

## 5. 容量、过期与淘汰

| 策略 | 默认值 | 配置键 | 说明 |
| :--- | :--- | :--- | :--- |
| 全局最大条目数 | 2000 | `app.semantic-cache.max-entries` | Caffeine `maximumWeight` + weigher，按桶内条目数计权，防止无界 OOM |
| 单桶最大条目数 | 32 | `app.semantic-cache.max-per-scope` | 超出后按 LRU 淘汰最久未命中条目 |
| 写入后过期 | 600 秒（10 分钟） | `app.semantic-cache.ttl-seconds` | Caffeine `expireAfterWrite` |
| 相似度阈值 | 0.96 | `app.semantic-cache.similarity-threshold` | 余弦相似度命中下限 |
| 是否缓存空结果 | 开启 | `app.semantic-cache.cache-empty-results` | 避免对无答案问题频繁打 LLM / 精排；关闭后空结果不入库 |
| 总开关 | 开启 | `app.semantic-cache.enabled` | 关闭后所有 lookup 记 `bypass` 直接放行 |

- 桶内 LRU 排序为**全序**：`lastAccessedAt → writtenAt → normalizedQuery` 三级 tie-break，避免同毫秒时间戳导致比较器违反全序契约。
- 写路径通过 Caffeine `asMap().compute(...)` 原子更新桶内列表；读路径持有不可变列表快照遍历，高并发下不抛 `ConcurrentModificationException`、不丢更新。
- 缓存的 `FusedHit` 列表写入时做**防御性拷贝**，返回时再拷贝一次；外部修改返回的 hits 不会污染缓存内部对象。

## 6. 失效策略

| 方法 | 触发场景（建议接入点） |
| :--- | :--- |
| `invalidateUser(userId)` | 用户注销 / 权限回收等需要整用户清缓存的场景 |
| `invalidateKb(userId, kbId)` | 文档上传完成、文档删除、文档重试重跑、KB 删除后；清除该用户 ALL 桶与包含该 kbId 的具体列表桶 |
| `clearAll()` | 运维手动全量清缓存 / 配置变更后兜底 |

建议在 `KnowledgeBaseService` 的 `deleteKb`、`deleteDocument`、`retryDocument`、`processDocumentAsync` 成功/失败收尾处调用 `invalidateKb(userId, kbId)`，防止变更后的语料被脏缓存命中。

## 7. 安全边界与防缓存污染

- **租户隔离优先**：分桶键首维即 `userId`，跨用户命中在键层面不可能发生；单测覆盖「向量完全相同、不同 userId 不命中」。
- **结果不可变快照**：入库与出参均为深拷贝；`FusedHit` 原对象引用不外露。
- **降级不阻断主流程**：lookup / put 内所有 Embedding 与缓存内部异常均被捕获并记日志，主检索管道不受影响；未配置 `EMBEDDING_API_KEY` 时缓存退化为纯精确文本短路，不报错。
- **空结果语义明确**：`Optional<CacheLookup>` 区分「未命中（empty）」与「命中空结果（present + `hits()` 为空）」，避免把无答案问题误判为缓存未命中而重复打 LLM。
- **不缓存敏感跨租户数据**：缓存键不含任何跨用户共享维度；ALL 桶仅在同一用户范围内生效。

## 8. 观测指标

Micrometer 注册 Counter（Prometheus 端点自动暴露为 `_total` 后缀）：

| 指标（Micrometer 名） | Prometheus 名 | 标签 | 含义 |
| :--- | :--- | :--- | :--- |
| `agent.semantic.cache.requests` | `agent_semantic_cache_requests_total` | `result=hit` | 语义 / 精确文本命中次数 |
| 同上 | 同上 | `result=miss` | 未命中，继续走真实管道 |
| 同上 | 同上 | `result=bypass` | 开关关闭或入参非法，直接放行 |

Grafana 建议面板：

- **命中率**：`sum(rate(agent_semantic_cache_requests_total{result="hit"}[5m])) / sum(rate(agent_semantic_cache_requests_total[5m]))`，按用户 / 模式可加标签维度（后续可扩展 `mode` 标签）。
- **三类请求 QPS**：`sum by (result) (rate(agent_semantic_cache_requests_total[5m]))`。
- **缓存收益估算**：命中率 × 检索管道平均耗时（可与 `agent.rag.search.duration` 计时器联动）。

## 9. 与 `KnowledgeBaseService.search` 的接入说明（已接线）

`SemanticSearchCache` 已接入 `KnowledgeBaseService.search(...)`，并在知识库删除、文档上传、重试、删除、异步入库收尾（含失败）及卡死恢复时调用 `invalidateKb` 失效缓存；同时保留原 12 参构造器兼容旧测试，生产 Spring 通过 13 参 `@Autowired` 构造器自动注入缓存 Bean。以下为接入契约说明：

```java
public List<HybridSearchFusion.FusedHit> search(Long userId, List<Long> kbIds, String query,
                                                int topK, double scoreThreshold, String mode)
```

### 9.1 构造器注入

在 `KnowledgeBaseService` 构造器参数列表末尾加入 `SemanticSearchCache` 并赋字段：

```java
private final SemanticSearchCache semanticSearchCache;

// 构造器参数末尾追加：SemanticSearchCache semanticSearchCache
this.semanticSearchCache = semanticSearchCache;
```

### 9.2 方法体接入（`search` 内，blank 守卫与 `effectiveMode` 归一化之后）

在 `String effectiveMode = ...;` 之后、`long startNs = ...` 之前插入命中短路；把原有三个 `return` 分支的结果汇总到局部变量 `result`，返回前写入缓存：

```java
public List<HybridSearchFusion.FusedHit> search(Long userId, List<Long> kbIds, String query,
                                                int topK, double scoreThreshold, String mode) {
    if (query == null || query.isBlank()) {
        return List.of();
    }
    String effectiveMode = (mode == null || mode.isBlank()) ? "HYBRID_RERANK" : mode.trim().toUpperCase();

    // === Semantic response cache: hit short-circuit ===
    var cached = semanticSearchCache.lookup(userId, kbIds, query, topK, scoreThreshold, effectiveMode);
    if (cached.isPresent()) {
        return cached.get().hits();
    }

    long startNs = System.nanoTime();
    try {
        // ...既有向量/词法召回与融合逻辑保持不变...
        List<HybridSearchFusion.FusedHit> result;
        if ("VECTOR".equals(effectiveMode)) {
            result = /* 既有 VECTOR 分支结果 */;
        } else if ("HYBRID_RERANK".equals(effectiveMode)) {
            result = /* 既有 rerank 分支结果 */;
        } else {
            result = /* 既有 HYBRID 分支结果 */;
        }
        semanticSearchCache.put(userId, kbIds, query, topK, scoreThreshold, effectiveMode, result);
        return result;
    } finally {
        meterRegistry.timer("agent.rag.search.duration", "mode", effectiveMode)
                .record(System.nanoTime() - startNs, java.util.concurrent.TimeUnit.NANOSECONDS);
    }
}
```

> 接入注意：`lookup` / `put` 内部已全量 try/catch 降级，接入代码无需额外包裹异常处理；`effectiveMode` 必须传入归一化后的模式串，与分桶键归一化规则一致。

### 9.3 失效调用点（可选但建议）

- `deleteKb`：删除 KB 后调用 `semanticSearchCache.invalidateKb(userId, kbId)`；
- `deleteDocument` / `retryDocument`：文档变更后调用 `semanticSearchCache.invalidateKb(userId, doc.getKbId())`；
- `processDocumentAsync` 收尾（COMPLETED / FAILED）：同上去失效，避免入库中 / 失败文档的片段被缓存命中。

## 10. 测试覆盖

`SemanticSearchCacheTest` 纯内存 + Mockito 自包含，不连 DashScope / Redis / MySQL，覆盖：

- 完全同 query 精确短路命中，第二次 lookup 不再调用 Embedding；
- 余弦 > 0.96 高相似度命中；正交向量低相似度 miss；
- 不同 `userId` 严格隔离（向量完全相同也不命中）；
- 不同 `kbIds`（ALL vs 具体列表、列表顺序、不同 ID 集合）、`topK`、`threshold`、`mode` 互不串结果；
- 向量维度不一致 / 全零向量不崩溃；
- Embedding 抛异常时 lookup 返回 miss 不抛错、put 不抛错（退化为文本-only 条目）；
- 单桶容量 LRU 淘汰、TTL 过期；
- `invalidateUser` / `invalidateKb`（含 ALL 桶）/ `clearAll` 精确清理；
- hit / miss / bypass Counter 正确累加；
- 空结果缓存与 miss 可区分、可配置关闭；
- 50 线程并发读写无异常、不丢更新；
- 外部修改返回的 hits 不污染缓存内部快照。
