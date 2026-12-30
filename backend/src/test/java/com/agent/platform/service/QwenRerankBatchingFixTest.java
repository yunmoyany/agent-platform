package com.agent.platform.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * KB-06: rerank candidates are sent in batches (<=10), passages are truncated, and topK is clamped.
 */
class QwenRerankBatchingFixTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void batchesLargeCandidateSetAndTruncatesPassages() throws Exception {
        List<Integer> batchSizes = new ArrayList<>();
        List<String> firstBatchDocs = new ArrayList<>();
        AtomicInteger calls = new AtomicInteger();
        JsonNode resp = MAPPER.readTree("{\"output\":{\"results\":[{\"index\":0,\"relevance_score\":0.9}]}}");

        QwenRerankService service = new QwenRerankService(CircuitBreaker.ofDefaults("rb"), new SimpleMeterRegistry()) {
            @Override
            public boolean isAvailable() {
                return true;
            }

            @Override
            protected JsonNode callRemoteRerankApi(String query, List<String> docs, int topN) {
                batchSizes.add(docs.size());
                if (calls.incrementAndGet() == 1) firstBatchDocs.addAll(docs);
                return resp;
            }
        };

        List<HybridSearchFusion.FusedHit> stage1 = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            stage1.add(new HybridSearchFusion.FusedHit((long) i, 1L, "doc" + i + ".md", i, "content-" + i, 0.5, 0.01, "vector"));
        }

        List<HybridSearchFusion.FusedHit> out = service.rerank("q", stage1, 5);
        assertEquals(2, calls.get());
        assertEquals(List.of(10, 2), batchSizes);
        assertTrue(out.size() <= 5);
        // First batch passage content should be intact; the scoring result comes from index 0.
        assertEquals("content-0", firstBatchDocs.get(0));
    }

    @Test
    void longPassageIsTruncatedBeforeRemoteCall() throws Exception {
        List<String> sentDocs = new ArrayList<>();
        JsonNode resp = MAPPER.readTree("{\"output\":{\"results\":[{\"index\":0,\"relevance_score\":0.9}]}}");
        QwenRerankService service = new QwenRerankService(CircuitBreaker.ofDefaults("rb2"), new SimpleMeterRegistry()) {
            @Override
            public boolean isAvailable() {
                return true;
            }

            @Override
            protected JsonNode callRemoteRerankApi(String query, List<String> docs, int topN) {
                sentDocs.addAll(docs);
                return resp;
            }
        };

        String longText = "x".repeat(3000);
        List<HybridSearchFusion.FusedHit> stage1 = List.of(
                new HybridSearchFusion.FusedHit(1L, 1L, "a.md", 0, longText, 0.5, 0.01, "vector"),
                new HybridSearchFusion.FusedHit(2L, 1L, "b.md", 1, "short", 0.4, 0.01, "vector"));

        service.rerank("q", stage1, 3);
        assertEquals(1500, sentDocs.get(0).length());
    }
}
