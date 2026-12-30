package com.agent.platform.metricguard;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Shared static parsing helpers for the Prometheus metric <-> Grafana dashboard <-> alert rules
 * <-> backend Micrometer registration consistency guard.
 *
 * <p>Pure file parsing + source regex scan; no Spring context, no Prometheus/Grafana/MySQL
 * connection.
 */
final class MetricGuardSupport {

    private MetricGuardSupport() {
    }

    /** A meter registration found in the backend Java source. */
    record SourceMeter(String micrometerName, String kind, Set<String> tagKeys, String sourceFile) {
    }

    /** One PromQL expression sampled from an ops config file. */
    record ExprSample(String origin, String expr) {
    }

    static final ObjectMapper JSON = new ObjectMapper();

    /**
     * Standard Micrometer / Spring / JVM / Hikari / Resilience4j auto-metric prefixes. Panels
     * and alerts referencing these are framework-provided and must not be checked against the
     * hand-written source registrations.
     */
    private static final List<String> STANDARD_PREFIXES = List.of(
            "resilience4j_", "jvm_", "process_", "system_", "logback_",
            "hikaricp_", "cache_", "http_server_", "disk_", "file_", "kafka_",
            "spring_", "tomcat_", "netty_", "jdbc_");

    private static final Set<String> STANDARD_EXACT = Set.of("up");

    private static final Pattern METER_CALL = Pattern.compile(
            "meterRegistry\\.(counter|timer)\\s*\\(\\s*\"([^\"]+)\"");
    private static final Pattern BUILDER = Pattern.compile(
            "(Counter|Timer)\\.builder\\s*\\(\\s*\"([^\"]+)\"");
    private static final Pattern TIMED_ANNOTATION = Pattern.compile(
            "@Timed\\s*\\(\\s*name\\s*=\\s*\"([^\"]+)\"");
    private static final Pattern TAG_CHAIN = Pattern.compile(
            "\\.tag\\s*\\(\\s*\"([^\"]+)\"");
    private static final Pattern QUOTED = Pattern.compile("\"([^\"]+)\"");
    private static final Pattern METRIC_TOKEN = Pattern.compile("[a-zA-Z_][a-zA-Z0-9_]*");
    private static final Pattern LABEL_MATCHER = Pattern.compile(
            "([a-zA-Z_][a-zA-Z0-9_]*)\\s*(=~|!=|=)");
    private static final Pattern BY_CLAUSE = Pattern.compile(
            "by\\s*\\(\\s*([^)]*)\\)", Pattern.CASE_INSENSITIVE);
    private static final Pattern IDENTIFIER = Pattern.compile("[a-zA-Z_][a-zA-Z0-9_]*");
    private static final Pattern ALERT_BLOCK_EXPR = Pattern.compile("expr:\\s*\\|");
    private static final Pattern ALERT_INLINE_EXPR = Pattern.compile("expr:\\s+([^|].*)");
    private static final Set<String> SERIES_SUFFIXES = Set.of(
            "_total", "_count", "_sum", "_max", "_min", "_bucket", "_seconds");

    // ------------------------------------------------------------------
    // Filesystem
    // ------------------------------------------------------------------

    static Path repoRoot() {
        Path dir = Path.of("").toAbsolutePath();
        while (dir != null) {
            if (Files.isRegularFile(dir.resolve(Path.of("ops", "grafana-dashboard.json")))) {
                return dir;
            }
            dir = dir.getParent();
        }
        throw new IllegalStateException("repository root not found");
    }

    static String read(Path rel) throws IOException {
        return Files.readString(repoRoot().resolve(rel), StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------------
    // Source registration scan
    // ------------------------------------------------------------------

    static List<SourceMeter> scanSourceMeters() throws IOException {
        Path src = repoRoot().resolve(Path.of("backend", "src", "main", "java"));
        List<SourceMeter> meters = new ArrayList<>();
        try (Stream<Path> files = Files.walk(src)) {
            List<Path> javaFiles = files.filter(p -> p.toString().endsWith(".java")).toList();
            for (Path file : javaFiles) {
                String text = Files.readString(file, StandardCharsets.UTF_8);
                scanFile(text, file.getFileName().toString(), meters);
            }
        }
        return meters;
    }

    private record Registration(String kind, String name, int start) {
    }

    private static void scanFile(String text, String fileName, List<SourceMeter> out) {
        List<Registration> matches = new ArrayList<>();
        Matcher m = METER_CALL.matcher(text);
        while (m.find()) {
            matches.add(new Registration(m.group(1), m.group(2), m.start()));
        }
        Matcher b = BUILDER.matcher(text);
        while (b.find()) {
            matches.add(new Registration(b.group(1).toLowerCase(), b.group(2), b.start()));
        }
        Matcher t = TIMED_ANNOTATION.matcher(text);
        while (t.find()) {
            matches.add(new Registration("timer", t.group(1), t.start()));
        }
        for (Registration reg : matches) {
            String statement = statementAt(text, reg.start());
            Set<String> tagKeys = extractTagKeys(statement, reg.name());
            out.add(new SourceMeter(reg.name(), reg.kind(), tagKeys, fileName));
        }
    }

    /** Take the registration statement text starting at the match start, up to the first semicolon. */
    private static String statementAt(String text, int start) {
        int semi = text.indexOf(';', start);
        String snippet = semi >= 0 ? text.substring(start, semi) : text.substring(start);
        // Cap at 30 lines to keep vararg parsing local to this registration.
        String[] lines = snippet.split("\\r?\\n", 31);
        return String.join("\n", lines);
    }

    private static Set<String> extractTagKeys(String statement, String meterName) {
        Set<String> keys = new LinkedHashSet<>();
        Matcher chain = TAG_CHAIN.matcher(statement);
        while (chain.find()) {
            keys.add(chain.group(1));
        }
        // Varargs form: meterRegistry.counter("name", "key1", value1, "key2", value2)
        List<String> quoted = new ArrayList<>();
        Matcher q = QUOTED.matcher(statement);
        while (q.find()) {
            quoted.add(q.group(1));
        }
        // First quoted literal is the meter name; the rest alternate key/value.
        for (int i = 1; i < quoted.size(); i += 2) {
            String candidate = quoted.get(i);
            if (!candidate.equals(meterName)) {
                keys.add(candidate);
            }
        }
        return keys;
    }

    // ------------------------------------------------------------------
    // Micrometer -> Prometheus naming
    // ------------------------------------------------------------------

    /** Prometheus base series name for a source registration (dots -> underscores, suffix applied). */
    static String promBase(SourceMeter meter) {
        String base = meter.micrometerName().replace('.', '_');
        return switch (meter.kind()) {
            case "counter" -> base.endsWith("_total") ? base : base + "_total";
            case "timer" -> base + "_seconds";
            default -> base;
        };
    }

    static Map<String, SourceMeter> byPromBase(List<SourceMeter> meters) {
        Map<String, SourceMeter> out = new java.util.LinkedHashMap<>();
        for (SourceMeter meter : meters) {
            out.put(promBase(meter), meter);
        }
        return out;
    }

    static boolean isStandardMetric(String token) {
        if (STANDARD_EXACT.contains(token)) {
            return true;
        }
        for (String prefix : STANDARD_PREFIXES) {
            if (token.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /** PromQL tokens this guard treats as metric candidates (business custom or known standard). */
    static boolean isMetricCandidate(String token) {
        return token.startsWith("agent_") || token.startsWith("sql_") || isStandardMetric(token);
    }

    private static String stripSeriesSuffix(String token) {
        String t = token;
        boolean changed = true;
        while (changed) {
            changed = false;
            for (String suffix : SERIES_SUFFIXES) {
                if (t.endsWith(suffix) && t.length() > suffix.length()) {
                    t = t.substring(0, t.length() - suffix.length());
                    changed = true;
                    break;
                }
            }
        }
        return t;
    }

    /** Resolve a Prometheus series token back to the source registration, or {@code null} if unknown. */
    static SourceMeter resolveMetric(String token, Map<String, SourceMeter> byBase) {
        for (Map.Entry<String, SourceMeter> entry : byBase.entrySet()) {
            if (entry.getKey().equals(token)) {
                return entry.getValue();
            }
        }
        String stripped = stripSeriesSuffix(token);
        for (Map.Entry<String, SourceMeter> entry : byBase.entrySet()) {
            if (entry.getKey().equals(stripped)) {
                return entry.getValue();
            }
        }
        for (Map.Entry<String, SourceMeter> entry : byBase.entrySet()) {
            if (token.startsWith(entry.getKey() + "_") || stripped.startsWith(entry.getKey() + "_")) {
                return entry.getValue();
            }
        }
        return null;
    }

    // ------------------------------------------------------------------
    // Expression extraction
    // ------------------------------------------------------------------

    static List<ExprSample> dashboardExprs(JsonNode dashboard) {
        List<ExprSample> out = new ArrayList<>();
        JsonNode panels = dashboard.path("panels");
        if (panels.isArray()) {
            for (JsonNode panel : panels) {
                String title = panel.path("title").asText("?");
                JsonNode targets = panel.path("targets");
                if (targets.isArray()) {
                    for (JsonNode target : targets) {
                        JsonNode expr = target.path("expr");
                        if (expr.isTextual() && !expr.asText().isBlank()) {
                            out.add(new ExprSample("dashboard panel[" + title + "]", expr.asText()));
                        }
                    }
                }
            }
        }
        return out;
    }

    static List<ExprSample> alertExprs(String yml) {
        List<ExprSample> out = new ArrayList<>();
        String[] lines = yml.split("\\r?\\n");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (ALERT_BLOCK_EXPR.matcher(line).find()) {
                StringBuilder block = new StringBuilder();
                int j = i + 1;
                Integer blockIndent = null;
                while (j < lines.length) {
                    String l = lines[j];
                    if (l.isBlank()) {
                        j++;
                        continue;
                    }
                    int currentIndent = indentOf(l);
                    if (blockIndent == null) {
                        blockIndent = currentIndent;
                    }
                    if (currentIndent < blockIndent) {
                        break;
                    }
                    block.append(l.trim()).append(' ');
                    j++;
                }
                out.add(new ExprSample("alert rule expr", block.toString().trim()));
                i = j - 1;
                continue;
            }
            Matcher inline = ALERT_INLINE_EXPR.matcher(line);
            if (inline.find()) {
                out.add(new ExprSample("alert rule expr", inline.group(1).trim()));
            }
        }
        return out;
    }

    private static int indentOf(String line) {
        int n = 0;
        while (n < line.length() && (line.charAt(n) == ' ' || line.charAt(n) == '\t')) {
            n++;
        }
        return n;
    }

    static List<String> metricTokens(String expr) {
        List<String> out = new ArrayList<>();
        Matcher m = METRIC_TOKEN.matcher(expr);
        while (m.find()) {
            out.add(m.group());
        }
        return out;
    }

    /**
     * Label keys appearing in a PromQL expression: both matcher keys ({@code status="ERROR"}) and
     * grouping keys in {@code by (tool, status)} clauses.
     */
    static Set<String> labelKeys(String expr) {
        Set<String> keys = new LinkedHashSet<>();
        Matcher m = LABEL_MATCHER.matcher(expr);
        while (m.find()) {
            keys.add(m.group(1));
        }
        Matcher by = BY_CLAUSE.matcher(expr);
        while (by.find()) {
            Matcher id = IDENTIFIER.matcher(by.group(1));
            while (id.find()) {
                keys.add(id.group());
            }
        }
        return keys;
    }
}
