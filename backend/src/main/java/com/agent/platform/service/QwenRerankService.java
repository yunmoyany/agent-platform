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
import java.util.Comparator;
import java.util.LinkedHashMap;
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

    private static final int RERANK_BATCH_SIZE = 10;
    private static final int MAX_PASSAGE_CHARS = 1500;
    private static final int MAX_TOP_K = 15;

    public List<HybridSearchFusion.FusedHit> rerank(String query, List<HybridSearchFusion.FusedHit> candidates, int topK) {
        if (candidates == null || candidates.isEmpty()) {
            return List.of();
        }
        int safeTopK = Math.max(1, Math.min(MAX_TOP_K, topK));
        if (!isAvailable() || candidates.size() <= 1) {
            return candidates.stream().limit(safeTopK).toList();
        }

        int n = candidates.size();
        Map<Integer, Double> scoreByIndex = new LinkedHashMap<>();
        long start = System.currentTimeMillis();

        try {
            boolean anySuccess = false;
            for (int startIdx = 0; startIdx < n; startIdx += RERANK_BATCH_SIZE) {
                int end = Math.min(n, startIdx + RERANK_BATCH_SIZE);
                List<String> batch = new ArrayList<>(end - startIdx);
                for (int i = startIdx; i < end; i++) {
                    batch.add(truncatePassage(candidates.get(i).getContent()));
                }
                JsonNode resp = (circuitBreaker != null)
                        ? circuitBreaker.executeSupplier(() -> callRemoteRerankApi(query, batch, batch.size()))
                        : callRemoteRerankApi(query, batch, batch.size());

                JsonNode results = resp == null ? null : resp.path("output").path("results");
                if (results != null && results.isArray() && !results.isEmpty()) {
                    anySuccess = true;
                    for (JsonNode item : results) {
                        int localIdx = item.path("index").asInt(-1);
                        if (localIdx >= 0 && localIdx < batch.size()) {
                            scoreByIndex.put(startIdx + localIdx, item.path("relevance_score").asDouble(0.0));
                        }
                    }
                }
            }

            if (!anySuccess || scoreByIndex.isEmpty()) {
                return candidates.stream().limit(safeTopK).toList();
            }

            List<HybridSearchFusion.FusedHit> ranked = new ArrayList<>(scoreByIndex.size());
            scoreByIndex.entrySet().stream()
                    .sorted(Comparator.<Map.Entry<Integer, Double>>comparingDouble(Map.Entry::getValue).reversed())
                    .limit(safeTopK)
                    .forEach(e -> {
                        HybridSearchFusion.FusedHit orig = candidates.get(e.getKey());
                        ranked.add(new HybridSearchFusion.FusedHit(
                                orig.getDocId(),
                                orig.getKbId(),
                                orig.getFilename(),
                                orig.getChunkIndex(),
                                orig.getContent(),
                                round4(e.getValue()),
                                orig.getRrfScore(),
                                orig.getSource() + "+rerank"
                        ));
                    });
            log.info("Neural Rerank done: model={}, candidates={}->{}, cost={}ms, cbState={}",
                    model, n, ranked.size(), System.currentTimeMillis() - start, getCircuitState());
            return ranked;
        } catch (CallNotPermittedException openEx) {
            recordFallback("circuit_open");
            log.warn("Rerank circuit breaker OPEN — fast-fallback to Stage-1 Hybrid RRF in {}ms",
                    System.currentTimeMillis() - start);
            return candidates.stream().limit(safeTopK).toList();
        } catch (Exception e) {
            recordFallback("error");
            log.warn("Rerank failed, falling back to Stage-1 Hybrid RRF (cbState={}): {}",
                    getCircuitState(), e.getMessage());
            return candidates.stream().limit(safeTopK).toList();
        }
    }

    private String truncatePassage(String content) {
        if (content == null) return "";
        return content.length() <= MAX_PASSAGE_CHARS ? content : content.substring(0, MAX_PASSAGE_CHARS);
    }

    private double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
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
