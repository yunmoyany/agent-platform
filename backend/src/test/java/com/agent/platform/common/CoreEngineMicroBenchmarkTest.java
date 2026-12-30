package com.agent.platform.common;

import com.agent.platform.service.HybridSearchFusion;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Micro-benchmark for core CPU-bound guardrails and ranking hot paths.
 *
 * <p><b>Stability note (why the timing assertions are shaped this way):</b></p>
 *
 * <p>On a loaded / shared machine, wall-clock per-op latency is dominated by occasional GC and
 * thread-scheduling preemptions, not by steady-state algorithmic cost. A single-batch P99 therefore
 * swings widely between runs (observed on this baseline: SQL validator P99 ranged 3.7ms–37.8ms
 * while its P50 stayed 1.6ms–2.7ms). Tight single-run P99 thresholds turn such preemptions into
 * random CI reds. To keep the guardrail useful while removing jitter false-positives, this test:</p>
 * <ul>
 *   <li>runs a warmup phase first, so JIT compilation and first-time class loading (notably
 *       JSqlParser) happen outside the measured window;</li>
 *   <li>repeats the measurement in {@link #ROUNDS} independent rounds and aggregates the
 *       <b>median</b> of the per-round P50 (steady state) and P90 (tail) — one noisy / preempted
 *       round cannot dominate the result;</li>
 *   <li>sets each threshold roughly one order of magnitude above the observed steady-state
 *       baseline, so a 2–3× CPU-contention spike stays green, while a real order-of-magnitude
 *       algorithmic regression (O(n²) string scan, regex backtracking, parser blow-up) still trips.
 *       The per-round latencies are printed in the assertion message for diagnosis.</li>
 * </ul>
 */
@Timeout(60)
class CoreEngineMicroBenchmarkTest {

    /** Number of independent measurement rounds; per-round P50/P90 are aggregated by median. */
    private static final int ROUNDS = 5;

    @Test
    void measureCoreGuardrailsAndFusionThroughput() {
        // 1. SafeSqlValidator (JSqlParser 5.2 AST parse + Multi-Tenant Row Rewrite + Limit)
        // Steady baseline ~2–6ms/op (JSqlParser parse). Thresholds: 60ms steady / 150ms tail —
        // ~10–20× baseline so sustained algorithmic regressions still trip, while absorbing
        // multi-JVM CPU scheduling preemptions (observed P90 32–45ms under 3–4 parallel Maven runs
        // while P50 stayed ~3–6ms; isolated runs stay well under 15ms).
        String sql = "SELECT s.title, COUNT(m.id) AS cnt FROM ai_session s JOIN ai_message m ON s.id = m.session_id " +
                "WHERE s.id > 0 OR 1 = 1 GROUP BY s.title ORDER BY cnt DESC";
        BenchResult sqlBench = runBench("SafeSqlValidator(AST+TenantRewrite)", 300, 300,
                60_000, 150_000,
                () -> SafeSqlValidator.validateForTenant(sql, 7L));

        // 2. SafeMathEvaluator (hand-written recursive-descent parser). Baseline ~5µs/op;
        // thresholds 4ms steady / 10ms tail give ample headroom under multi-JVM contention.
        BenchResult mathBench = runBench("SafeMathEvaluator(RecursiveDescent)", 500, 1000,
                4_000, 10_000,
                () -> SafeMathEvaluator.evaluate("(3.5 * 8 + 12.25) / 2.5 + 2 ^ 10 % 17"));

        // 3. HybridSearchFusion (RRF fusion over 15 vector + 15 lexical hits). Baseline ~15µs/op;
        // thresholds 1ms steady / 2ms tail give ~50–100× headroom.
        HybridSearchFusion fusion = new HybridSearchFusion();
        List<HybridSearchFusion.RankedItem> vec = new ArrayList<>();
        List<HybridSearchFusion.RankedItem> lex = new ArrayList<>();
        for (int i = 0; i < 15; i++) {
            vec.add(new HybridSearchFusion.RankedItem("1:" + i, 1L, 1L, "doc.md", i, "chunk " + i, 0.95 - i * 0.02));
            lex.add(new HybridSearchFusion.RankedItem("1:" + (14 - i), 1L, 1L, "doc.md", 14 - i, "chunk " + (14 - i), 0.90 - i * 0.03));
        }
        BenchResult rrfBench = runBench("HybridSearchFusion(RRF-30->Top10)", 500, 1000,
                1_000, 2_000,
                () -> fusion.fuse(vec, lex, 10));

        // 4. CryptoUtil (AES-256-GCM encrypt + decrypt round-trip). Baseline ~35µs/op;
        // thresholds 3ms steady / 5ms tail give ~90× headroom over baseline.
        CryptoUtil crypto = new CryptoUtil("BenchmarkSecretKeyForAes256Gcm2026");
        BenchResult cryptoBench = runBench("CryptoUtil(AES-256-GCM RoundTrip)", 500, 1000,
                3_000, 5_000,
                () -> {
                    String enc = crypto.encrypt("sk-live-benchmark-api-key-1234567890abcdef");
                    crypto.decrypt(enc);
                });

        System.out.printf("BENCHMARK_SUMMARY | %s | %s | %s | %s%n", sqlBench, mathBench, rrfBench, cryptoBench);
    }

    /**
     * Warms up, then runs {@link #ROUNDS} rounds of {@code iters} measurements; aggregates the
     * median of per-round P50 (steady state) and P90 (tail) and asserts both stay under the given
     * thresholds (microseconds).
     */
    private BenchResult runBench(String name, int warmup, int iters,
                                 long steadyThresholdUs, long tailThresholdUs, Runnable task) {
        for (int i = 0; i < warmup; i++) {
            task.run();
        }

        List<Double> roundP50 = new ArrayList<>();
        List<Double> roundP90 = new ArrayList<>();
        long totalNs = 0;
        for (int r = 0; r < ROUNDS; r++) {
            long[] samplesNs = new long[iters];
            long roundStart = System.nanoTime();
            for (int i = 0; i < iters; i++) {
                long s = System.nanoTime();
                task.run();
                samplesNs[i] = System.nanoTime() - s;
            }
            totalNs += System.nanoTime() - roundStart;
            Arrays.sort(samplesNs);
            roundP50.add(samplesNs[(int) (iters * 0.50)] / 1000.0);
            roundP90.add(samplesNs[(int) (iters * 0.90)] / 1000.0);
        }

        double steadyMedianUs = median(roundP50);
        double tailMedianUs = median(roundP90);
        long opsPerSec = Math.round(ROUNDS * iters / (totalNs / 1_000_000_000.0));

        String detail = "per-round P50(us)=" + roundP50 + ", per-round P90(us)=" + roundP90;
        assertTrue(steadyMedianUs < steadyThresholdUs,
                name + " steady-state median P50=" + steadyMedianUs + "us exceeds threshold "
                        + steadyThresholdUs + "us [" + detail + "]");
        assertTrue(tailMedianUs < tailThresholdUs,
                name + " median P90=" + tailMedianUs + "us exceeds threshold "
                        + tailThresholdUs + "us [" + detail + "]");

        return new BenchResult(name, opsPerSec, steadyMedianUs, tailMedianUs);
    }

    private static double median(List<Double> values) {
        List<Double> sorted = new ArrayList<>(values);
        sorted.sort(Double::compare);
        return sorted.get(sorted.size() / 2);
    }

    private record BenchResult(String name, long opsPerSec, double p50MedianUs, double p90MedianUs) {
        @Override
        public String toString() {
            return String.format("%s: %,d ops/s (median P50=%.1f us, median P90=%.1f us)",
                    name, opsPerSec, p50MedianUs, p90MedianUs);
        }
    }
}
