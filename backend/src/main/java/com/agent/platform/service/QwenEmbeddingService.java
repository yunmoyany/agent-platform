package com.agent.platform.service;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.common.ErrorTextSanitizer;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.github.resilience4j.retry.Retry;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;

/**
 * OpenAI-compatible Embedding client configured for Alibaba DashScope Qwen (text-embedding-v4, 1024-dim).
 * Production engineering features:
 *   - Two-level query vector cache: L1 Caffeine (local sub-ms, 10m TTL) + L2 Redis (distributed 24h TTL)
 *   - Single-Flight request coalescing (`inFlight`) to eliminate cache stampede on concurrent cold queries
 *   - Resilience4j exponential-backoff retry for transient 429/5xx/network errors
 *   - Automatic micro-batching (<= 10 texts per request to comply with DashScope batch limits)
 */
@Slf4j
@Service
public class QwenEmbeddingService {

    private final RestClient restClient;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final Retry embeddingRetry;
    private final MeterRegistry meterRegistry;

    private final Cache<String, List<Double>> l1Cache = Caffeine.newBuilder()
            .maximumSize(2_000)
            .expireAfterWrite(Duration.ofMinutes(10))
            .recordStats()
            .build();

    private final ConcurrentHashMap<String, CompletableFuture<List<Double>>> inFlight = new ConcurrentHashMap<>();

    @Value("${app.embedding.base-url:https://dashscope.aliyuncs.com/compatible-mode/v1}")
    private String baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1";

    @Value("${app.embedding.api-key:}")
    private String apiKey = "";

    @Value("${app.embedding.model:text-embedding-v4}")
    private String model = "text-embedding-v4";

    @Value("${app.embedding.dimensions:1024}")
    private int dimensions = 1024;

    @Value("${app.embedding.batch-size:10}")
    private int batchSize = 10;

    @Autowired
    public QwenEmbeddingService(StringRedisTemplate redisTemplate,
                                ObjectMapper objectMapper,
                                @Autowired(required = false) @Qualifier("qwenEmbeddingRetry") Retry embeddingRetry,
                                @Autowired(required = false) MeterRegistry meterRegistry) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.embeddingRetry = embeddingRetry;
        this.meterRegistry = meterRegistry;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(10_000);
        factory.setReadTimeout(60_000);
        this.restClient = RestClient.builder().requestFactory(factory).build();
    }

    public int getDimensions() {
        return dimensions;
    }

    public String getModel() {
        return model;
    }

    public boolean isConfigured() {
        return apiKey != null && !apiKey.isBlank();
    }

    /**
     * Embeds a single search query with L1 Caffeine + L2 Redis caching and Single-Flight stampede protection.
     */
    public List<Double> embedQuery(String query) {
        String cacheKey = "agent:emb:q:" + model + ":" + dimensions + ":" + sha256(query);

        // 1. L1 local Caffeine cache (sub-millisecond hit, zero network RTT)
        List<Double> l1Hit = l1Cache.getIfPresent(cacheKey);
        if (l1Hit != null) {
            recordCacheTier("l1");
            return l1Hit;
        }

        // 2. L2 distributed Redis cache (24h TTL shared across replicas)
        List<Double> l2Hit = readRedisCache(cacheKey);
        if (l2Hit != null) {
            l1Cache.put(cacheKey, l2Hit);
            recordCacheTier("l2");
            return l2Hit;
        }

        // 3. Single-Flight request coalescing: concurrent cold misses share ONE upstream API call
        CompletableFuture<List<Double>> created = new CompletableFuture<>();
        CompletableFuture<List<Double>> existing = inFlight.putIfAbsent(cacheKey, created);
        if (existing != null) {
            recordCacheTier("coalesced");
            return joinCoalesced(existing);
        }

        recordCacheTier("miss");
        try {
            List<Double> vector = embedBatch(List.of(query)).get(0);
            l1Cache.put(cacheKey, vector);
            writeRedisCache(cacheKey, vector);
            created.complete(vector);
            return vector;
        } catch (Throwable t) {
            created.completeExceptionally(t);
            throw t;
        } finally {
            inFlight.remove(cacheKey, created);
        }
    }

    /**
     * Embeds a list of document chunks, automatically splitting into batches <= batchSize (default 10 for DashScope).
     */
    public List<List<Double>> embedBatch(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return List.of();
        }
        List<List<Double>> allVectors = new ArrayList<>(texts.size());
        int step = Math.max(1, batchSize);

        for (int i = 0; i < texts.size(); i += step) {
            List<String> sub = texts.subList(i, Math.min(texts.size(), i + step));
            List<List<Double>> batchVectors = executeBatchWithRetry(sub);
            allVectors.addAll(batchVectors);
        }
        return allVectors;
    }

    private List<List<Double>> executeBatchWithRetry(List<String> sub) {
        if (embeddingRetry == null) {
            return callRemoteEmbeddingApi(sub);
        }
        return Retry.decorateSupplier(embeddingRetry, () -> callRemoteEmbeddingApi(sub)).get();
    }

    protected List<List<Double>> callRemoteEmbeddingApi(List<String> sub) {
        if (apiKey == null || apiKey.isBlank()) {
            throw new BusinessException(ErrorCode.EMBEDDING_ERROR,
                    "未配置千问向量模型 API Key（EMBEDDING_API_KEY），无法执行向量化");
        }
        String url = baseUrl.replaceAll("/+$", "") + "/embeddings";
        long t0 = System.currentTimeMillis();
        try {
            Map<String, Object> body = Map.of(
                    "model", model,
                    "input", sub,
                    "dimensions", dimensions
            );
            JsonNode resp = restClient.post()
                    .uri(url)
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("Authorization", "Bearer " + apiKey.trim())
                    .body(body)
                    .retrieve()
                    .body(JsonNode.class);

            JsonNode dataArr = resp == null ? null : resp.path("data");
            if (dataArr == null || !dataArr.isArray() || dataArr.size() != sub.size()) {
                throw new BusinessException(ErrorCode.EMBEDDING_ERROR, "千问向量接口返回条数不匹配");
            }

            // Sort by index to guarantee deterministic ordering
            List<List<Double>> batchVectors = new ArrayList<>(sub.size());
            for (int k = 0; k < sub.size(); k++) {
                batchVectors.add(null);
            }
            for (JsonNode item : dataArr) {
                int idx = item.path("index").asInt();
                JsonNode embNode = item.path("embedding");
                if (idx < 0 || idx >= sub.size() || embNode == null || !embNode.isArray()) {
                    throw new BusinessException(ErrorCode.EMBEDDING_ERROR, "千问向量接口返回缺少有效向量（index=" + idx + "）");
                }
                List<Double> vec = new ArrayList<>(embNode.size());
                for (JsonNode v : embNode) {
                    vec.add(v.asDouble());
                }
                batchVectors.set(idx, vec);
            }
            for (int k = 0; k < sub.size(); k++) {
                List<Double> vec = batchVectors.get(k);
                if (vec == null || vec.isEmpty()) {
                    throw new BusinessException(ErrorCode.EMBEDDING_ERROR, "千问向量接口返回缺少第 " + k + " 条向量");
                }
            }
            log.info("Qwen embedding batch done: model={}, count={}, dim={}, cost={}ms",
                    model, sub.size(), batchVectors.get(0).size(), System.currentTimeMillis() - t0);
            return batchVectors;
        } catch (BusinessException be) {
            throw be;
        } catch (RuntimeException re) {
            log.warn("Qwen embedding transient call failure: {}", re.getMessage());
            throw re;
        } catch (Exception e) {
            log.error("Qwen embedding call failed: {}", e.getMessage());
            throw new BusinessException(ErrorCode.EMBEDDING_ERROR,
                    "千问向量化调用失败: " + scrub(e), e);
        }
    }

    /** 上游异常消息经脱敏后再进入上抛的业务异常，避免 URL/内网地址/密钥串泄露；完整堆栈保留在服务端日志。 */
    private static String scrub(Throwable e) {
        return ErrorTextSanitizer.scrubSensitive(e == null ? null : e.getMessage(), "上游服务调用异常");
    }

    public Map<String, Object> cacheStats() {
        var s = l1Cache.stats();
        return Map.of(
                "l1Size", l1Cache.estimatedSize(),
                "l1HitRate", Math.round(s.hitRate() * 10000.0) / 100.0,
                "l1Hits", s.hitCount(),
                "l1Misses", s.missCount()
        );
    }

    private List<Double> readRedisCache(String cacheKey) {
        if (redisTemplate == null) return null;
        try {
            String cached = redisTemplate.opsForValue().get(cacheKey);
            if (cached != null && !cached.isBlank()) {
                return objectMapper.readValue(cached, new TypeReference<>() {});
            }
        } catch (Exception e) {
            log.debug("Redis L2 embedding cache read skipped: {}", e.getMessage());
        }
        return null;
    }

    private void writeRedisCache(String cacheKey, List<Double> vector) {
        if (redisTemplate == null) return;
        try {
            redisTemplate.opsForValue().set(cacheKey, objectMapper.writeValueAsString(vector), Duration.ofHours(24));
        } catch (Exception e) {
            log.debug("Redis L2 embedding cache write skipped: {}", e.getMessage());
        }
    }

    private List<Double> joinCoalesced(CompletableFuture<List<Double>> future) {
        try {
            return future.join();
        } catch (CompletionException ce) {
            if (ce.getCause() instanceof RuntimeException re) {
                throw re;
            }
            throw new BusinessException(ErrorCode.EMBEDDING_ERROR, "并发向量化合并等待失败: " + scrub(ce), ce.getCause());
        }
    }

    private void recordCacheTier(String tier) {
        if (meterRegistry != null) {
            meterRegistry.counter("agent.embedding.cache.requests", "tier", tier).increment();
        }
    }

    private String sha256(String text) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(h).substring(0, 24);
        } catch (Exception e) {
            return String.valueOf(text.hashCode());
        }
    }
}
