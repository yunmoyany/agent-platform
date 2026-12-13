package com.agent.platform.service;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Stage-2 Neural Cross-Encoder Reranker backed by Alibaba DashScope `gte-rerank-v2`.
 * Jointly scores (query, passage) pairs after Stage-1 Hybrid RRF recall and degrades gracefully
 * to Stage-1 RRF ordering if unconfigured or temporarily unreachable.
 */
@Slf4j
@Service
public class QwenRerankService {

    private final RestClient restClient;

    @Value("${app.rerank.endpoint:https://dashscope.aliyuncs.com/api/v1/services/rerank/text-rerank/text-rerank}")
    private String endpoint;

    @Value("${app.rerank.api-key:${app.embedding.api-key:}}")
    private String apiKey;

    @Value("${app.rerank.model:gte-rerank-v2}")
    private String model;

    @Value("${app.rerank.enabled:true}")
    private boolean enabled;

    public QwenRerankService() {
        SimpleClientHttpRequestFactory f = new SimpleClientHttpRequestFactory();
        f.setConnectTimeout(5_000);
        f.setReadTimeout(15_000);
        this.restClient = RestClient.builder().requestFactory(f).build();
    }

    public boolean isAvailable() {
        return enabled && apiKey != null && !apiKey.isBlank();
    }

    public String getModel() {
        return model;
    }

    public List<HybridSearchFusion.FusedHit> rerank(String query, List<HybridSearchFusion.FusedHit> candidates, int topK) {
        if (candidates == null || candidates.isEmpty()) {
            return List.of();
        }
        if (!isAvailable() || candidates.size() <= 1) {
            return candidates.stream().limit(topK).toList();
        }

        List<String> docs = candidates.stream().map(HybridSearchFusion.FusedHit::getContent).toList();
        int topN = Math.min(Math.max(1, topK), candidates.size());
        long start = System.currentTimeMillis();

        try {
            Map<String, Object> body = Map.of(
                    "model", model,
                    "input", Map.of("query", query, "documents", docs),
                    "parameters", Map.of("return_documents", false, "top_n", topN)
            );
            JsonNode resp = restClient.post()
                    .uri(endpoint)
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("Authorization", "Bearer " + apiKey.trim())
                    .body(body)
                    .retrieve()
                    .body(JsonNode.class);

            JsonNode results = resp == null ? null : resp.path("output").path("results");
            if (results == null || !results.isArray() || results.isEmpty()) {
                return candidates.stream().limit(topK).toList();
            }

            List<HybridSearchFusion.FusedHit> reranked = new ArrayList<>(results.size());
            for (JsonNode item : results) {
                int idx = item.path("index").asInt(-1);
                double rel = item.path("relevance_score").asDouble(0.0);
                if (idx >= 0 && idx < candidates.size()) {
                    HybridSearchFusion.FusedHit orig = candidates.get(idx);
                    reranked.add(new HybridSearchFusion.FusedHit(
                            orig.getDocId(),
                            orig.getKbId(),
                            orig.getFilename(),
                            orig.getChunkIndex(),
                            orig.getContent(),
                            Math.round(rel * 10000.0) / 10000.0,
                            orig.getRrfScore(),
                            orig.getSource() + "+rerank"
                    ));
                }
            }
            log.info("Neural Rerank done: model={}, candidates={}->{}, cost={}ms",
                    model, candidates.size(), reranked.size(), System.currentTimeMillis() - start);
            return reranked.isEmpty() ? candidates.stream().limit(topK).toList() : reranked;
        } catch (Exception e) {
            log.warn("Rerank failed, falling back to Stage-1 Hybrid RRF: {}", e.getMessage());
            return candidates.stream().limit(topK).toList();
        }
    }
}
