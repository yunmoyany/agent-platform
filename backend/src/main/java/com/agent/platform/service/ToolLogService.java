package com.agent.platform.service;

import com.agent.platform.common.ErrorTextSanitizer;
import com.agent.platform.entity.AiToolLog;
import com.agent.platform.mapper.MessageMapper;
import com.agent.platform.mapper.ToolLogMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.regex.Pattern;

@Slf4j
@Service
public class ToolLogService {

    /**
     * Credential keys recognized in tool params / results. Matching is case-insensitive and
     * tolerates underscores/hyphens in the key name. Error-message infrastructure scrubbing
     * (JDBC URLs, IPs/ports, paths, secret assignments) is delegated to {@link ErrorTextSanitizer}.
     */
    private static final String SECRET_KEY =
            "password|passwd|api[_-]?key|apikey|secret|token|authorization|bearer|access[_-]?key|access[_-]?token|credential";

    /** JSON string value: {@code "password": "secret"}. */
    private static final Pattern SECRET_JSON = Pattern.compile(
            "(\"(?:" + SECRET_KEY + ")\"\\s*:\\s*)\"([^\"]*)\"", Pattern.CASE_INSENSITIVE);

    /** Bare {@code key=value} / {@code key: value} credential fragment (quotes tolerated). */
    private static final Pattern SECRET_KV = Pattern.compile(
            "(?i)(" + SECRET_KEY + ")\\s*[=:]\\s*['\"]?([^\\s,;&\"'\\\\]+)['\"]?");

    /** Authorization header bearer token. */
    private static final Pattern BEARER = Pattern.compile("(?i)Bearer\\s+[A-Za-z0-9._~+/=-]+");

    private static final String MASK = "***";

    private final ToolLogMapper toolLogMapper;
    private final MessageMapper messageMapper;
    private final io.micrometer.core.instrument.MeterRegistry meterRegistry;

    public ToolLogService(ToolLogMapper toolLogMapper,
                          MessageMapper messageMapper,
                          io.micrometer.core.instrument.MeterRegistry meterRegistry) {
        this.toolLogMapper = toolLogMapper;
        this.messageMapper = messageMapper;
        this.meterRegistry = meterRegistry;
    }

    public void record(Long userId, Long sessionId, Long messageId, String traceId,
                       String toolName, String toolSource, String toolParams, String toolResult,
                       String status, String errorMessage, long costTimeMs) {
        try {
            AiToolLog row = new AiToolLog();
            row.setUserId(userId);
            row.setSessionId(sessionId);
            row.setMessageId(messageId);
            row.setTraceId(traceId);
            row.setToolName(toolName);
            row.setToolSource(toolSource);
            // Truncate before masking so regex runs on a bounded string (no ReDoS); then mask
            // credential patterns before the row is persisted. Error-message infrastructure
            // literals are scrubbed by the shared ErrorTextSanitizer.
            row.setToolParams(maskSecrets(safeTruncate(toolParams, 4000)));
            row.setToolResult(maskSecrets(safeTruncate(toolResult, 8000)));
            row.setStatus(status);
            row.setErrorMessage(ErrorTextSanitizer.scrubSensitive(safeTruncate(errorMessage, 480), null));
            row.setCostTimeMs(costTimeMs);
            toolLogMapper.insert(row);
            meterRegistry.counter("agent.tool.calls.total",
                    "tool", toolName == null ? "unknown" : toolName,
                    "source", toolSource == null ? "BUILTIN" : toolSource,
                    "status", status == null ? "UNKNOWN" : status).increment();
        } catch (Exception e) {
            log.warn("Failed to persist ai_tool_log: {}", e.getMessage());
        }
    }

    public void backfillMessageId(Long userId, Long sessionId, String traceId, Long messageId) {
        if (messageId == null || traceId == null || traceId.isBlank()) return;
        try {
            toolLogMapper.update(null,
                    Wrappers.<AiToolLog>lambdaUpdate()
                            .eq(AiToolLog::getUserId, userId)
                            .eq(AiToolLog::getSessionId, sessionId)
                            .eq(AiToolLog::getTraceId, traceId)
                            .isNull(AiToolLog::getMessageId)
                            .set(AiToolLog::getMessageId, messageId));
        } catch (Exception e) {
            log.warn("Failed to backfill messageId on ai_tool_log: {}", e.getMessage());
        }
    }

    public Page<AiToolLog> queryLogs(Long userId, String toolName, String toolSource,
                                     String status, int pageNum, int pageSize) {
        var wrapper = Wrappers.<AiToolLog>lambdaQuery()
                .eq(AiToolLog::getUserId, userId)
                .orderByDesc(AiToolLog::getId);
        if (toolName != null && !toolName.isBlank()) {
            wrapper.like(AiToolLog::getToolName, toolName.trim());
        }
        if (toolSource != null && !toolSource.isBlank()) {
            wrapper.eq(AiToolLog::getToolSource, toolSource.trim().toUpperCase());
        }
        if (status != null && !status.isBlank()) {
            wrapper.eq(AiToolLog::getStatus, status.trim().toUpperCase());
        }
        return toolLogMapper.selectPage(new Page<>(Math.max(1, pageNum), Math.min(100, Math.max(1, pageSize))), wrapper);
    }

    /**
     * Computes observability KPIs via SQL push-down aggregation backed by V4 covering indexes,
     * avoiding full-row LONGTEXT deserialization into JVM heap.
     */
    public Map<String, Object> stats(Long userId) {
        Map<String, Object> toolSummary = toolLogMapper.summarizeByUser(userId);
        long totalCalls = toLong(toolSummary, "totalCalls");
        long successCalls = toLong(toolSummary, "successCalls");
        long avgLatencyMs = toLong(toolSummary, "avgLatencyMs");
        double successRate = totalCalls == 0 ? 100.0 : Math.round((successCalls * 1000.0) / totalCalls) / 10.0;

        List<Map<String, Object>> rawTop = toolLogMapper.topToolsByUser(userId);
        List<Map<String, Object>> topTools = (rawTop == null ? List.<Map<String, Object>>of() : rawTop).stream()
                .map(row -> Map.<String, Object>of(
                        "toolName", String.valueOf(row.getOrDefault("toolName", "unknown")),
                        "count", toLong(row, "cnt")))
                .toList();

        Map<String, Object> msgSummary = messageMapper.summarizeAssistantTokensByUser(userId);
        long totalMessages = toLong(msgSummary, "totalMessages");
        long promptTokens = toLong(msgSummary, "promptTokens");
        long completionTokens = toLong(msgSummary, "completionTokens");

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("totalCalls", totalCalls);
        res.put("successCalls", successCalls);
        res.put("successRate", successRate);
        res.put("avgLatencyMs", avgLatencyMs);
        res.put("totalMessages", totalMessages);
        res.put("promptTokens", promptTokens);
        res.put("completionTokens", completionTokens);
        res.put("totalTokens", promptTokens + completionTokens);
        res.put("topTools", topTools);
        return res;
    }

    private long toLong(Map<String, Object> row, String key) {
        if (row == null) return 0L;
        Object val = row.get(key);
        if (val == null) {
            // Handle case-insensitive JDBC drivers / column aliases
            for (var e : row.entrySet()) {
                if (e.getKey() != null && e.getKey().equalsIgnoreCase(key) && e.getValue() != null) {
                    val = e.getValue();
                    break;
                }
            }
        }
        if (val instanceof Number n) return n.longValue();
        try {
            return val == null ? 0L : Long.parseLong(val.toString());
        } catch (Exception e) {
            return 0L;
        }
    }

    private String truncate(String s, int max) {
        return safeTruncate(s, max);
    }

    /** Code-point-safe truncation: never splits an emoji / surrogate pair. */
    private static String safeTruncate(String s, int max) {
        if (s == null) return null;
        if (s.length() <= max) return s;
        int end = s.offsetByCodePoints(0, max);
        return s.substring(0, end) + "...";
    }

    /** Masks credential patterns in params / result text. */
    private static String maskSecrets(String input) {
        if (input == null) return null;
        String s = input;
        // Bearer first: KV masking of `Authorization: Bearer <token>` would otherwise strip the
        // `Bearer` prefix and leave the raw token dangling.
        s = BEARER.matcher(s).replaceAll("Bearer " + MASK);
        s = SECRET_JSON.matcher(s).replaceAll("$1\"" + MASK + "\"");
        s = SECRET_KV.matcher(s).replaceAll("$1=" + MASK);
        return s;
    }
}
