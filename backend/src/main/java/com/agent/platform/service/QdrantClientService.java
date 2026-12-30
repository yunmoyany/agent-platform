package com.agent.platform.service;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.common.ErrorTextSanitizer;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

import java.util.*;

/**
 * Qdrant REST API Client for production-grade vector storage (HNSW Cosine index + multi-tenant payload filtering).
 */
@Slf4j
@Service
public class QdrantClientService {

    private final RestClient restClient;
    private final QwenEmbeddingService embeddingService;

    @Value("${app.qdrant.url:http://localhost:6333}")
    private String qdrantUrl;

    @Value("${app.qdrant.collection:agent_kb_chunks}")
    private String collection;

    private volatile boolean collectionReady = false;

    public QdrantClientService(QwenEmbeddingService embeddingService) {
        this.embeddingService = embeddingService;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(5_000);
        factory.setReadTimeout(30_000);
        this.restClient = RestClient.builder().requestFactory(factory).build();
    }

    public boolean isHealthy() {
        try {
            String resp = restClient.get()
                    .uri(baseUrl() + "/readyz")
                    .retrieve()
                    .body(String.class);
            return resp != null && resp.toLowerCase().contains("ready");
        } catch (Exception e) {
            return false;
        }
    }

    public synchronized void ensureCollection() {
        if (collectionReady) {
            return;
        }
        int dim = embeddingService.getDimensions();
        try {
            JsonNode info = restClient.get()
                    .uri(baseUrl() + "/collections/{col}", collection)
                    .retrieve()
                    .body(JsonNode.class);
            int existingDim = info == null ? -1
                    : info.path("result").path("config").path("params").path("vectors").path("size").asInt(-1);
            if (existingDim == dim) {
                collectionReady = true;
                return;
            }
            if (existingDim > 0 && existingDim != dim) {
                log.warn("Qdrant collection {} dim mismatch ({} != {}), recreating...", collection, existingDim, dim);
                restClient.delete().uri(baseUrl() + "/collections/{col}", collection).retrieve().toBodilessEntity();
            }
        } catch (HttpClientErrorException.NotFound ignored) {
            // Create below
        } catch (Exception e) {
            log.warn("Qdrant collection check warning: {}", e.getMessage());
        }

        Map<String, Object> createReq = Map.of(
                "vectors", Map.of("size", dim, "distance", "Cosine"),
                "hnsw_config", Map.of("m", 16, "ef_construct", 100)
        );
        try {
            restClient.put()
                    .uri(baseUrl() + "/collections/{col}", collection)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(createReq)
                    .retrieve()
                    .toBodilessEntity();
        } catch (HttpClientErrorException e) {
            // 并发启动 / 多实例同时首次初始化时，集合可能已被其它节点创建：409 冲突视为幂等成功，其余状态码上抛
            if (e.getStatusCode().value() == 409) {
                log.debug("Qdrant collection {} already exists (409), treat create as idempotent", collection);
            } else {
                throw e;
            }
        }

        // Create payload indexes for fast multi-tenant & KB filtering
        createPayloadIndex("user_id", "integer");
        createPayloadIndex("kb_id", "integer");
        createPayloadIndex("doc_id", "integer");
        collectionReady = true;
        log.info("Qdrant collection ready: {} (dim={}, Cosine HNSW)", collection, dim);
    }

    public void upsertPoints(List<QdrantPoint> points) {
        if (points == null || points.isEmpty()) return;
        ensureCollection();
        List<Map<String, Object>> rawPoints = new ArrayList<>(points.size());
        for (QdrantPoint p : points) {
            rawPoints.add(Map.of(
                    "id", p.getId(),
                    "vector", p.getVector(),
                    "payload", p.getPayload()
            ));
        }
        try {
            restClient.put()
                    .uri(baseUrl() + "/collections/{col}/points?wait=true", collection)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("points", rawPoints))
                    .retrieve()
                    .toBodilessEntity();
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.RAG_ERROR, "写入 Qdrant 向量失败: " + scrub(e), e);
        }
    }

    public void deleteByDocId(Long userId, Long docId) {
        deleteByField(userId, "doc_id", docId);
    }

    public void deleteByKbId(Long userId, Long kbId) {
        deleteByField(userId, "kb_id", kbId);
    }

    public List<VectorHit> search(List<Double> queryVector, Long userId, List<Long> kbIds, int topK, double scoreThreshold) {
        ensureCollection();
        List<Map<String, Object>> must = new ArrayList<>();
        if (userId != null) {
            must.add(Map.of("key", "user_id", "match", Map.of("value", userId)));
        }
        if (kbIds != null && !kbIds.isEmpty()) {
            must.add(Map.of("key", "kb_id", "match", Map.of("any", kbIds)));
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("vector", queryVector);
        body.put("limit", Math.max(1, topK));
        body.put("with_payload", true);
        if (scoreThreshold > 0) {
            body.put("score_threshold", scoreThreshold);
        }
        if (!must.isEmpty()) {
            body.put("filter", Map.of("must", must));
        }

        try {
            JsonNode resp = restClient.post()
                    .uri(baseUrl() + "/collections/{col}/points/search", collection)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .body(JsonNode.class);

            List<VectorHit> hits = new ArrayList<>();
            JsonNode result = resp == null ? null : resp.path("result");
            if (result != null && result.isArray()) {
                for (JsonNode n : result) {
                    JsonNode pl = n.path("payload");
                    hits.add(new VectorHit(
                            n.path("id").asText(),
                            pl.path("doc_id").asLong(),
                            pl.path("kb_id").asLong(),
                            pl.path("filename").asText("unknown"),
                            pl.path("chunk_index").asInt(),
                            pl.path("content").asText(""),
                            n.path("score").asDouble()
                    ));
                }
            }
            return hits;
        } catch (Exception e) {
            log.error("Qdrant vector search failed: {}", e.getMessage());
            throw new BusinessException(ErrorCode.RAG_ERROR, "向量检索失败: " + scrub(e), e);
        }
    }

    private void deleteByField(Long userId, String field, Long value) {
        ensureCollection();
        List<Map<String, Object>> must = new ArrayList<>();
        if (userId != null) {
            must.add(Map.of("key", "user_id", "match", Map.of("value", userId)));
        }
        must.add(Map.of("key", field, "match", Map.of("value", value)));
        try {
            Map<String, Object> req = Map.of(
                    "filter", Map.of("must", must)
            );
            restClient.post()
                    .uri(baseUrl() + "/collections/{col}/points/delete?wait=true", collection)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(req)
                    .retrieve()
                    .toBodilessEntity();
        } catch (Exception e) {
            log.error("Qdrant delete by {}={} (user_id={}) failed: {}", field, value, userId, e.getMessage());
            throw new BusinessException(ErrorCode.RAG_ERROR, "清理向量库失败: " + scrub(e), e);
        }
    }

    private void createPayloadIndex(String field, String schema) {
        try {
            restClient.put()
                    .uri(baseUrl() + "/collections/{col}/index", collection)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("field_name", field, "field_schema", schema))
                    .retrieve()
                    .toBodilessEntity();
        } catch (Exception e) {
            log.debug("Payload index creation skipped for {}: {}", field, e.getMessage());
        }
    }

    /** 上游异常消息经脱敏后再进入上抛的业务异常，避免 URL/内网地址/密钥串泄露；完整堆栈保留在服务端日志。 */
    private static String scrub(Throwable e) {
        return ErrorTextSanitizer.scrubSensitive(e == null ? null : e.getMessage(), "向量库调用异常");
    }

    private String baseUrl() {
        return qdrantUrl.replaceAll("/+$", "");
    }

    @Data
    @AllArgsConstructor
    public static class QdrantPoint {
        private String id;
        private List<Double> vector;
        private Map<String, Object> payload;
    }

    @Data
    @AllArgsConstructor
    public static class VectorHit {
        private String pointId;
        private Long docId;
        private Long kbId;
        private String filename;
        private int chunkIndex;
        private String content;
        private double score;
    }
}
