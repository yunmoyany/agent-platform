package com.agent.platform.common;

import com.agent.platform.service.HybridSearchFusion;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Reproducible micro-benchmark for core CPU-bound guardrails and ranking hot paths.
 * Outputs verified ops/sec & P50/P99 latencies on the current JVM (Java 21).
 */
class CoreEngineMicroBenchmarkTest {

    @Test
    void measureCoreGuardrailsAndFusionThroughput() {
        // 1. SafeSqlValidator (JSqlParser 5.2 AST parse + Multi-Tenant Row Rewrite + Limit)
        String sql = "SELECT s.title, COUNT(m.id) AS cnt FROM ai_session s JOIN ai_message m ON s.id = m.session_id " +
                "WHERE s.id > 0 OR 1 = 1 GROUP BY s.title ORDER BY cnt DESC";
        BenchResult sqlBench = runBench("SafeSqlValidator(AST+TenantRewrite)", 200, 1000,
                () -> SafeSqlValidator.validateForTenant(sql, 7L));

        // 2. SafeMathEvaluator (Hand-written recursive-descent parser)
        BenchResult mathBench = runBench("SafeMathEvaluator(RecursiveDescent)", 500, 5000,
                () -> SafeMathEvaluator.evaluate("(3.5 * 8 + 12.25) / 2.5 + 2 ^ 10 % 17"));

        // 3. HybridSearchFusion (RRF fusion over 15 vector + 15 lexical hits)
        HybridSearchFusion fusion = new HybridSearchFusion();
        List<HybridSearchFusion.RankedItem> vec = new ArrayList<>();
        List<HybridSearchFusion.RankedItem> lex = new ArrayList<>();
        for (int i = 0; i < 15; i++) {
            vec.add(new HybridSearchFusion.RankedItem("1:" + i, 1L, 1L, "doc.md", i, "chunk " + i, 0.95 - i * 0.02));
            lex.add(new HybridSearchFusion.RankedItem("1:" + (14 - i), 1L, 1L, "doc.md", 14 - i, "chunk " + (14 - i), 0.90 - i * 0.03));
        }
        BenchResult rrfBench = runBench("HybridSearchFusion(RRF-30->Top10)", 500, 5000,
                () -> fusion.fuse(vec, lex, 10));

        // 4. CryptoUtil (AES-256-GCM encrypt + decrypt round-trip)
        CryptoUtil crypto = new CryptoUtil("BenchmarkSecretKeyForAes256Gcm2026");
        BenchResult cryptoBench = runBench("CryptoUtil(AES-256-GCM RoundTrip)", 500, 2000, () -> {
            String enc = crypto.encrypt("sk-live-benchmark-api-key-1234567890abcdef");
            crypto.decrypt(enc);
        });

        System.out.printf("BENCHMARK_SUMMARY | %s | %s | %s | %s%n", sqlBench, mathBench, rrfBench, cryptoBench);

        assertTrue(sqlBench.p99Us < 50_000, "AST SQL validation P99 should stay well under 50ms");
        assertTrue(mathBench.p99Us < 5_000, "SafeMathEvaluator P99 should stay well under 5ms");
        assertTrue(rrfBench.p99Us < 5_000, "RRF fusion P99 should stay well under 5ms");
        assertTrue(cryptoBench.p99Us < 10_000, "AES-256-GCM round-trip P99 should stay well under 10ms");
    }

    private BenchResult runBench(String name, int warmup, int iters, Runnable task) {
        for (int i = 0; i < warmup; i++) {
            task.run();
        }
        long[] samplesNs = new long[iters];
        long totalStart = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            long s = System.nanoTime();
            task.run();
            samplesNs[i] = System.nanoTime() - s;
        }
        long totalNs = System.nanoTime() - totalStart;
        Arrays.sort(samplesNs);
        double p50Us = samplesNs[(int) (iters * 0.50)] / 1000.0;
        double p99Us = samplesNs[(int) (iters * 0.99)] / 1000.0;
        long opsPerSec = Math.round(iters / (totalNs / 1_000_000_000.0));
        return new BenchResult(name, opsPerSec, p50Us, p99Us);
    }

    private record BenchResult(String name, long opsPerSec, double p50Us, double p99Us) {
        @Override
        public String toString() {
            return String.format("%s: %,d ops/s (P50=%.1f us, P99=%.1f us)", name, opsPerSec, p50Us, p99Us);
        }
    }
}
