package com.agent.platform.service;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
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

/**
 * OpenAI-compatible Embedding client configured for Alibaba DashScope Qwen (text-embedding-v4, 1024-dim).
 * Features:
 *   - Automatic micro-batching (<= 10 texts per request to comply with DashScope batch limits)
 *   - Redis query embedding cache to cut latency & API costs for repeated semantic queries
 */
@Slf4j
@Service
public class QwenEmbeddingService {

    private final RestClient restClient;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    @Value("${app.embedding.base-url:https://dashscope.aliyuncs.com/compatible-mode/v1}")
    private String baseUrl;

    @Value("${app.embedding.api-key:}")
    private String apiKey;

    @Value("${app.embedding.model:text-embedding-v4}")
    private String model;

    @Value("${app.embedding.dimensions:1024}")
    private int dimensions;

    @Value("${app.embedding.batch-size:10}")
    private int batchSize;

    public QwenEmbeddingService(StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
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
     * Embeds a single search query with Redis caching (TTL 24h).
     */
    public List<Double> embedQuery(String query) {
        String cacheKey = "agent:emb:q:" + model + ":" + dimensions + ":" + sha256(query);
        try {
            String cached = redisTemplate.opsForValue().get(cacheKey);
            if (cached != null && !cached.isBlank()) {
                return objectMapper.readValue(cached, new TypeReference<>() {});
            }
        } catch (Exception e) {
            log.debug("Redis embedding cache read skipped: {}", e.getMessage());
        }

        List<Double> vector = embedBatch(List.of(query)).get(0);
        try {
            redisTemplate.opsForValue().set(cacheKey, objectMapper.writeValueAsString(vector), Duration.ofHours(24));
        } catch (Exception e) {
            log.debug("Redis embedding cache write skipped: {}", e.getMessage());
        }
        return vector;
    }

    /**
     * Embeds a list of document chunks, automatically splitting into batches <= batchSize (default 10 for DashScope).
     */
    public List<List<Double>> embedBatch(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return List.of();
        }
        if (apiKey == null || apiKey.isBlank()) {
            throw new BusinessException(ErrorCode.EMBEDDING_ERROR,
                    "未配置千问向量模型 API Key（EMBEDDING_API_KEY），无法执行向量化");
        }

        String url = baseUrl.replaceAll("/+$", "") + "/embeddings";
        List<List<Double>> allVectors = new ArrayList<>(texts.size());
        int step = Math.max(1, batchSize);

        for (int i = 0; i < texts.size(); i += step) {
            List<String> sub = texts.subList(i, Math.min(texts.size(), i + step));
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
                    List<Double> vec = new ArrayList<>(embNode.size());
                    for (JsonNode v : embNode) {
                        vec.add(v.asDouble());
                    }
                    batchVectors.set(idx, vec);
                }
                allVectors.addAll(batchVectors);
                log.info("Qwen embedding batch done: model={}, count={}, dim={}, cost={}ms",
                        model, sub.size(), batchVectors.get(0).size(), System.currentTimeMillis() - t0);
            } catch (BusinessException be) {
                throw be;
            } catch (Exception e) {
                log.error("Qwen embedding call failed: {}", e.getMessage());
                throw new BusinessException(ErrorCode.EMBEDDING_ERROR, "千问向量化调用失败: " + e.getMessage(), e);
            }
        }
        return allVectors;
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
