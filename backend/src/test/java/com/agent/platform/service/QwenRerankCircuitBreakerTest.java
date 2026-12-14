package com.agent.platform.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.ResourceAccessException;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class QwenRerankCircuitBreakerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void opensCircuitAfterFailureThresholdAndFastFallbacksToStage1Rrf() {
        CircuitBreaker cb = CircuitBreaker.of("testRerankCb", CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(5)
                .minimumNumberOfCalls(5)
                .failureRateThreshold(50.0f)
                .waitDurationInOpenState(Duration.ofSeconds(30))
                .build());
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();
        AtomicInteger remoteCalls = new AtomicInteger(0);

        QwenRerankService service = new QwenRerankService(cb, metrics) {
            @Override
            public boolean isAvailable() {
                return true;
            }

            @Override
            protected JsonNode callRemoteRerankApi(String query, List<String> docs, int topN) {
                remoteCalls.incrementAndGet();
                throw new ResourceAccessException("DashScope timeout");
            }
        };

        List<HybridSearchFusion.FusedHit> stage1 = List.of(
                new HybridSearchFusion.FusedHit(1L, 1L, "a.md", 0, "doc A", 0.91, 0.015, "vector+keyword"),
                new HybridSearchFusion.FusedHit(2L, 1L, "b.md", 1, "doc B", 0.85, 0.011, "vector")
        );

        // 5 consecutive failures trip the circuit breaker into OPEN state
        for (int i = 0; i < 5; i++) {
            List<HybridSearchFusion.FusedHit> out = service.rerank("q", stage1, 2);
            assertEquals(2, out.size());
            assertEquals("a.md", out.get(0).getFilename());
        }
        assertEquals("OPEN", service.getCircuitState());
        assertEquals(5, remoteCalls.get());

        // Next 20 calls MUST short-circuit in < 1ms without invoking remote API at all
        long t0 = System.nanoTime();
        for (int i = 0; i < 20; i++) {
            List<HybridSearchFusion.FusedHit> out = service.rerank("q", stage1, 2);
            assertEquals("a.md", out.get(0).getFilename());
        }
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;

        assertEquals(5, remoteCalls.get(), "Circuit OPEN must short-circuit and never call failing upstream");
        assertEquals(20.0, metrics.counter("agent.rerank.fallback.total", "reason", "circuit_open").count());
        assertTrue(elapsedMs < 200, "20 fast-fail fallback calls should finish almost instantaneously, took " + elapsedMs + "ms");
    }

    @Test
    void reordersCandidatesByCrossEncoderScoreWhenHealthy() throws Exception {
        CircuitBreaker cb = CircuitBreaker.ofDefaults("healthyRerankCb");
        JsonNode mockResp = MAPPER.readTree("""
                {"output":{"results":[
                  {"index":1,"relevance_score":0.9812},
                  {"index":0,"relevance_score":0.6420}
                ]}}
                """);

        QwenRerankService service = new QwenRerankService(cb, new SimpleMeterRegistry()) {
            @Override
            public boolean isAvailable() {
                return true;
            }

            @Override
            protected JsonNode callRemoteRerankApi(String query, List<String> docs, int topN) {
                return mockResp;
            }
        };

        List<HybridSearchFusion.FusedHit> stage1 = List.of(
                new HybridSearchFusion.FusedHit(1L, 1L, "first.md", 0, "doc 1", 0.90, 0.015, "vector"),
                new HybridSearchFusion.FusedHit(2L, 1L, "second.md", 1, "doc 2", 0.85, 0.012, "vector+keyword")
        );

        List<HybridSearchFusion.FusedHit> reranked = service.rerank("test", stage1, 2);
        assertEquals("second.md", reranked.get(0).getFilename());
        assertEquals(0.9812, reranked.get(0).getScore());
        assertEquals("vector+keyword+rerank", reranked.get(0).getSource());
        assertEquals("CLOSED", service.getCircuitState());
    }
}
