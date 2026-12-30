package com.agent.platform.metricguard;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Cross-layer consistency between Prometheus metrics referenced by the Grafana dashboard and the
 * alert rules, and the Micrometer meters actually registered in the backend Java source.
 *
 * <p>Guards against two production observability defects:
 * <ul>
 *   <li>a panel/alert references a custom metric that no code registers (panel never fills, alert
 *       never fires);</li>
 *   <li>a label matcher / grouping key in PromQL uses a tag key that the code never tags on that
 *       meter (matcher evaluates to an empty series, i.e. a permanently-false alert).</li>
 * </ul>
 *
 * <p>Standard Micrometer / Spring / JVM / Hikari / Resilience4j auto-metrics are skipped by
 * prefix whitelist.
 */
class MetricRegistrationConsistencyTest {

    /** Ops-referenced custom meters that must exist in source with exactly these tag keys. */
    private static final Map<String, Set<String>> EXPECTED_OPS_METERS = Map.of(
            "agent_tool_calls_total", Set.of("tool", "source", "status"),
            "agent_embedding_cache_requests_total", Set.of("tier"),
            "agent_rerank_fallback_total", Set.of("reason"),
            "agent_rag_search_duration_seconds", Set.of("mode"),
            "agent_semantic_cache_requests_total", Set.of("result"));

    private static List<MetricGuardSupport.ExprSample> dashboardExprs() throws Exception {
        JsonNode dashboard = MetricGuardSupport.JSON.readTree(
                MetricGuardSupport.read(Path.of("ops", "grafana-dashboard.json")));
        return MetricGuardSupport.dashboardExprs(dashboard);
    }

    private static List<MetricGuardSupport.ExprSample> alertExprs() throws Exception {
        String yml = MetricGuardSupport.read(Path.of("ops", "alert-rules.yml"));
        return MetricGuardSupport.alertExprs(yml);
    }

    @Test
    void backendSourceRegistersExpectedOpsMetersWithExactTags() throws Exception {
        List<MetricGuardSupport.SourceMeter> meters = MetricGuardSupport.scanSourceMeters();
        assertFalse(meters.isEmpty(), "backend source must register at least one Micrometer meter");
        Map<String, MetricGuardSupport.SourceMeter> byBase = MetricGuardSupport.byPromBase(meters);

        for (Map.Entry<String, Set<String>> expected : EXPECTED_OPS_METERS.entrySet()) {
            MetricGuardSupport.SourceMeter meter = byBase.get(expected.getKey());
            assertTrue(meter != null,
                    "ops-referenced metric " + expected.getKey() + " has no source registration");
            assertEquals(expected.getValue(), meter.tagKeys(),
                    "tag keys drifted for " + expected.getKey());
        }
    }

    @Test
    void everySourceRegistrationHasNonBlankNameAndKind() throws Exception {
        List<MetricGuardSupport.SourceMeter> meters = MetricGuardSupport.scanSourceMeters();
        for (MetricGuardSupport.SourceMeter meter : meters) {
            assertFalse(meter.micrometerName().isBlank(), "meter name must not be blank");
            assertTrue(meter.kind().matches("counter|timer|gauge"),
                    "unrecognized meter kind: " + meter.kind());
        }
    }

    @Test
    void noTwoSourceMetersCollideOnPrometheusBaseName() throws Exception {
        List<MetricGuardSupport.SourceMeter> meters = MetricGuardSupport.scanSourceMeters();
        Map<String, List<String>> collisions = new LinkedHashMap<>();
        for (MetricGuardSupport.SourceMeter meter : meters) {
            String base = MetricGuardSupport.promBase(meter);
            collisions.computeIfAbsent(base, k -> new ArrayList<>()).add(meter.micrometerName());
        }
        for (Map.Entry<String, List<String>> entry : collisions.entrySet()) {
            assertEquals(1, entry.getValue().size(),
                    "Prometheus base " + entry.getKey() + " collides: " + entry.getValue());
        }
    }

    @Test
    void dashboardCustomMetricsAllExistInSource() throws Exception {
        Map<String, MetricGuardSupport.SourceMeter> byBase =
                MetricGuardSupport.byPromBase(MetricGuardSupport.scanSourceMeters());
        List<String> phantoms = new ArrayList<>();
        Set<String> referencedBases = new LinkedHashSet<>();

        for (MetricGuardSupport.ExprSample sample : dashboardExprs()) {
            for (String token : MetricGuardSupport.metricTokens(sample.expr())) {
                if (!MetricGuardSupport.isMetricCandidate(token) || MetricGuardSupport.isStandardMetric(token)) {
                    continue;
                }
                MetricGuardSupport.SourceMeter meter = MetricGuardSupport.resolveMetric(token, byBase);
                if (meter == null) {
                    phantoms.add(sample.origin() + " -> " + token);
                } else {
                    referencedBases.add(MetricGuardSupport.promBase(meter));
                }
            }
        }
        assertTrue(referencedBases.containsAll(EXPECTED_OPS_METERS.keySet()),
                "dashboard stopped referencing one of the expected ops meters: " + referencedBases);
        assertTrue(phantoms.isEmpty(), "phantom dashboard metrics with no source registration:\n" + String.join("\n", phantoms));
    }

    @Test
    void alertCustomMetricsAllExistInSource() throws Exception {
        Map<String, MetricGuardSupport.SourceMeter> byBase =
                MetricGuardSupport.byPromBase(MetricGuardSupport.scanSourceMeters());
        List<String> phantoms = new ArrayList<>();

        for (MetricGuardSupport.ExprSample sample : alertExprs()) {
            for (String token : MetricGuardSupport.metricTokens(sample.expr())) {
                if (!MetricGuardSupport.isMetricCandidate(token) || MetricGuardSupport.isStandardMetric(token)) {
                    continue;
                }
                if (MetricGuardSupport.resolveMetric(token, byBase) == null) {
                    phantoms.add(sample.origin() + " -> " + token);
                }
            }
        }
        assertTrue(phantoms.isEmpty(), "phantom alert metrics with no source registration:\n" + String.join("\n", phantoms));
    }

    @Test
    void dashboardLabelKeysMatchSourceTags() throws Exception {
        Map<String, MetricGuardSupport.SourceMeter> byBase =
                MetricGuardSupport.byPromBase(MetricGuardSupport.scanSourceMeters());
        List<String> mismatches = new ArrayList<>();

        for (MetricGuardSupport.ExprSample sample : dashboardExprs()) {
            Set<String> keys = MetricGuardSupport.labelKeys(sample.expr());
            for (String token : MetricGuardSupport.metricTokens(sample.expr())) {
                if (!MetricGuardSupport.isMetricCandidate(token) || MetricGuardSupport.isStandardMetric(token)) {
                    continue;
                }
                MetricGuardSupport.SourceMeter meter = MetricGuardSupport.resolveMetric(token, byBase);
                if (meter == null) {
                    continue; // phantom reported by the dedicated phantom test
                }
                for (String key : keys) {
                    if (!meter.tagKeys().contains(key)) {
                        mismatches.add(sample.origin() + " -> " + token + " uses tag '" + key
                                + "' but source tags are " + meter.tagKeys());
                    }
                }
            }
        }
        assertTrue(mismatches.isEmpty(), "dashboard label keys do not match source tags:\n" + String.join("\n", mismatches));
    }

    @Test
    void alertLabelKeysMatchSourceTags() throws Exception {
        Map<String, MetricGuardSupport.SourceMeter> byBase =
                MetricGuardSupport.byPromBase(MetricGuardSupport.scanSourceMeters());
        List<String> mismatches = new ArrayList<>();

        for (MetricGuardSupport.ExprSample sample : alertExprs()) {
            Set<String> keys = MetricGuardSupport.labelKeys(sample.expr());
            for (String token : MetricGuardSupport.metricTokens(sample.expr())) {
                if (!MetricGuardSupport.isMetricCandidate(token) || MetricGuardSupport.isStandardMetric(token)) {
                    continue;
                }
                MetricGuardSupport.SourceMeter meter = MetricGuardSupport.resolveMetric(token, byBase);
                if (meter == null) {
                    continue;
                }
                for (String key : keys) {
                    if (!meter.tagKeys().contains(key)) {
                        mismatches.add(sample.origin() + " -> " + token + " uses tag '" + key
                                + "' but source tags are " + meter.tagKeys());
                    }
                }
            }
        }
        assertTrue(mismatches.isEmpty(), "alert label keys do not match source tags:\n" + String.join("\n", mismatches));
    }

    @Test
    void scannedSourceInventoryIsDocumented() throws Exception {
        List<MetricGuardSupport.SourceMeter> meters = MetricGuardSupport.scanSourceMeters();
        Map<String, MetricGuardSupport.SourceMeter> byBase = MetricGuardSupport.byPromBase(meters);
        // Meters that exist in code but are not surfaced on the dashboard yet.
        assertTrue(byBase.containsKey("sql_tool_query_seconds"), "SQL tool query timer should be registered");
        assertTrue(byBase.containsKey("sql_tool_slow_total"), "SQL tool slow counter should be registered");
        assertTrue(byBase.containsKey("agent_sandbox_executions_total"), "sandbox executions counter should be registered");
        assertTrue(byBase.containsKey("agent_sandbox_duration_seconds"), "sandbox duration timer should be registered");
        assertEquals(9, meters.size(), "source meter inventory drifted; update the guard if meters were added/removed");
    }
}
