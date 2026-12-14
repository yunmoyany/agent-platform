package com.agent.platform.service;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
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
 * Protected by a Resilience4j CircuitBreaker:
 *   - Jointly scores (query, passage) pairs after Stage-1 Hybrid RRF recall
 *   - Short-circuits to Stage-1 RRF in <1ms when the circuit is OPEN, preventing thread-pool
 *     exhaustion during upstream outages or high-latency spikes
 */
@Slf4j
@Service
public class QwenRerankService {

    private final RestClient restClient;
    private final CircuitBreaker circuitBreaker;
    private final MeterRegistry meterRegistry;

    @Value("${app.rerank.endpoint:https://dashscope.aliyuncs.com/api/v1/services/rerank/text-rerank/text-rerank}")
    private String endpoint = "https://dashscope.aliyuncs.com/api/v1/services/rerank/text-rerank/text-rerank";

    @Value("${app.rerank.api-key:${app.embedding.api-key:}}")
    private String apiKey = "";

    @Value("${app.rerank.model:gte-rerank-v2}")
    private String model = "gte-rerank-v2";

    @Value("${app.rerank.enabled:true}")
    private boolean enabled = true;

    @Autowired
    public QwenRerankService(@Autowired(required = false) @Qualifier("qwenRerankCircuitBreaker") CircuitBreaker circuitBreaker,
                             @Autowired(required = false) MeterRegistry meterRegistry) {
        this.circuitBreaker = circuitBreaker;
        this.meterRegistry = meterRegistry;
        SimpleClientHttpRequestFactory f = new SimpleClientHttpRequestFactory();
        f.setConnectTimeout(4_000);
        f.setReadTimeout(10_000);
        this.restClient = RestClient.builder().requestFactory(f).build();
    }

    public boolean isAvailable() {
        return enabled && apiKey != null && !apiKey.isBlank();
    }

    public String getModel() {
        return model;
    }

    public String getCircuitState() {
        return circuitBreaker == null ? "DISABLED" : circuitBreaker.getState().name();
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
            JsonNode resp = (circuitBreaker != null)
                    ? circuitBreaker.executeSupplier(() -> callRemoteRerankApi(query, docs, topN))
                    : callRemoteRerankApi(query, docs, topN);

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
            log.info("Neural Rerank done: model={}, candidates={}->{}, cost={}ms, cbState={}",
                    model, candidates.size(), reranked.size(), System.currentTimeMillis() - start, getCircuitState());
            return reranked.isEmpty() ? candidates.stream().limit(topK).toList() : reranked;
        } catch (CallNotPermittedException openEx) {
            recordFallback("circuit_open");
            log.warn("Rerank circuit breaker OPEN — fast-fallback to Stage-1 Hybrid RRF in {}ms",
                    System.currentTimeMillis() - start);
            return candidates.stream().limit(topK).toList();
        } catch (Exception e) {
            recordFallback("error");
            log.warn("Rerank failed, falling back to Stage-1 Hybrid RRF (cbState={}): {}",
                    getCircuitState(), e.getMessage());
            return candidates.stream().limit(topK).toList();
        }
    }

    protected JsonNode callRemoteRerankApi(String query, List<String> docs, int topN) {
        Map<String, Object> body = Map.of(
                "model", model,
                "input", Map.of("query", query, "documents", docs),
                "parameters", Map.of("return_documents", false, "top_n", topN)
        );
        return restClient.post()
                .uri(endpoint)
                .contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", "Bearer " + apiKey.trim())
                .body(body)
                .retrieve()
                .body(JsonNode.class);
    }

    private void recordFallback(String reason) {
        if (meterRegistry != null) {
            meterRegistry.counter("agent.rerank.fallback.total", "reason", reason).increment();
        }
    }
}
