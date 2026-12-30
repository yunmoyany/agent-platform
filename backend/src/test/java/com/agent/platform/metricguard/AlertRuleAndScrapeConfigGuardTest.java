package com.agent.platform.metricguard;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Structural guard for {@code ops/alert-rules.yml} and {@code ops/prometheus.yml}: required
 * sections, no tabs, balanced parentheses in every expression, rule files referenced on disk,
 * and the scrape target/metrics path matching the backend service. Pure text parsing, no
 * Prometheus connection.
 */
class AlertRuleAndScrapeConfigGuardTest {

    private static final Pattern ALERT_NAME = Pattern.compile(
            "^\\s*-?\\s*alert:\\s*([A-Za-z0-9_]+)", Pattern.MULTILINE);
    private static final Pattern RULE_FILE = Pattern.compile("rule_files:\\s*\\n((?:\\s+-\\s*\"?[^\"]+\"?\\s*\\n?)+)");

    @Test
    void alertRulesYamlHasGroupsAndNoTabs() throws Exception {
        String yml = MetricGuardSupport.read(Path.of("ops", "alert-rules.yml"));
        assertTrue(yml.contains("groups:"), "alert rules must declare a top-level groups: key");
        assertFalse(Pattern.compile("^\\t", Pattern.MULTILINE).matcher(yml).find(),
                "alert-rules.yml must not contain tab characters");
    }

    @Test
    void alertRulesCarryNamedRulesWithExpressions() throws Exception {
        String yml = MetricGuardSupport.read(Path.of("ops", "alert-rules.yml"));
        Matcher names = ALERT_NAME.matcher(yml);
        int ruleCount = 0;
        while (names.find()) {
            assertFalse(names.group(1).isBlank(), "rule name must not be blank");
            ruleCount++;
        }
        List<MetricGuardSupport.ExprSample> exprs = MetricGuardSupport.alertExprs(yml);
        assertEquals(ruleCount, exprs.size(), "every alert rule must parse exactly one expression");
        assertTrue(ruleCount >= 4, "expected the SLO alert group to carry at least four rules");
    }

    @Test
    void everyAlertExprHasBalancedParentheses() throws Exception {
        String yml = MetricGuardSupport.read(Path.of("ops", "alert-rules.yml"));
        for (MetricGuardSupport.ExprSample sample : MetricGuardSupport.alertExprs(yml)) {
            long open = sample.expr().chars().filter(c -> c == '(').count();
            long close = sample.expr().chars().filter(c -> c == ')').count();
            assertEquals(open, close, "unbalanced parentheses in: " + sample.expr());
            assertFalse(sample.expr().isBlank(), "alert expression must not be blank");
        }
    }

    @Test
    void ruleFilesReferencedOnDisk() throws Exception {
        Path prom = MetricGuardSupport.repoRoot().resolve(Path.of("ops", "prometheus.yml"));
        String yml = Files.readString(prom, java.nio.charset.StandardCharsets.UTF_8);
        Matcher files = RULE_FILE.matcher(yml);
        assertTrue(files.find(), "prometheus.yml must declare a rule_files section");
        Matcher ref = Pattern.compile("\"?([A-Za-z0-9_.-]+\\.yml)\"?").matcher(files.group(1));
        boolean resolved = false;
        while (ref.find()) {
            Path referenced = prom.resolveSibling(ref.group(1));
            assertTrue(Files.isRegularFile(referenced),
                    "rule file " + ref.group(1) + " referenced by prometheus.yml must exist on disk");
            resolved = true;
        }
        assertTrue(resolved, "at least one rule file must be referenced");
    }

    @Test
    void prometheusScrapeTargetsBackendActuator() throws Exception {
        String yml = MetricGuardSupport.read(Path.of("ops", "prometheus.yml"));
        assertTrue(yml.contains("metrics_path: \"/actuator/prometheus\""),
                "scrape metrics_path must be the actuator prometheus endpoint");
        assertTrue(yml.contains("backend:8083"),
                "scrape target must point at the compose backend service on port 8083");
        assertFalse(Pattern.compile("^\\t", Pattern.MULTILINE).matcher(yml).find(),
                "prometheus.yml must not contain tab characters");
    }
}
