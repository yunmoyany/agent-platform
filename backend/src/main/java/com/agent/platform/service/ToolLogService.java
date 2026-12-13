package com.agent.platform.service;

import com.agent.platform.entity.AiMessage;
import com.agent.platform.entity.AiToolLog;
import com.agent.platform.mapper.MessageMapper;
import com.agent.platform.mapper.ToolLogMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.stream.Collectors;

@Slf4j
@Service
public class ToolLogService {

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
            row.setToolParams(truncate(toolParams, 4000));
            row.setToolResult(truncate(toolResult, 8000));
            row.setStatus(status);
            row.setErrorMessage(truncate(errorMessage, 480));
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

    public Map<String, Object> stats(Long userId) {
        List<AiToolLog> logs = toolLogMapper.selectList(
                Wrappers.<AiToolLog>lambdaQuery()
                        .eq(AiToolLog::getUserId, userId)
                        .orderByDesc(AiToolLog::getId)
                        .last("LIMIT 1000"));

        long totalCalls = logs.size();
        long successCalls = logs.stream().filter(l -> "SUCCESS".equals(l.getStatus())).count();
        double successRate = totalCalls == 0 ? 100.0 : Math.round((successCalls * 1000.0) / totalCalls) / 10.0;
        long avgLatencyMs = totalCalls == 0 ? 0
                : Math.round(logs.stream().mapToLong(l -> l.getCostTimeMs() == null ? 0 : l.getCostTimeMs()).average().orElse(0));

        Map<String, Long> byTool = logs.stream()
                .collect(Collectors.groupingBy(AiToolLog::getToolName, Collectors.counting()));
        List<Map<String, Object>> topTools = byTool.entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                .limit(8)
                .map(e -> Map.<String, Object>of("toolName", e.getKey(), "count", e.getValue()))
                .toList();

        // Aggregate assistant token usage from ai_message
        List<AiMessage> msgs = messageMapper.selectList(
                Wrappers.<AiMessage>lambdaQuery()
                        .eq(AiMessage::getUserId, userId)
                        .eq(AiMessage::getRole, "assistant")
                        .orderByDesc(AiMessage::getId)
                        .last("LIMIT 1000"));
        long promptTokens = msgs.stream().mapToLong(m -> m.getPromptTokens() == null ? 0 : m.getPromptTokens()).sum();
        long completionTokens = msgs.stream().mapToLong(m -> m.getCompletionTokens() == null ? 0 : m.getCompletionTokens()).sum();

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("totalCalls", totalCalls);
        res.put("successCalls", successCalls);
        res.put("successRate", successRate);
        res.put("avgLatencyMs", avgLatencyMs);
        res.put("totalMessages", msgs.size());
        res.put("promptTokens", promptTokens);
        res.put("completionTokens", completionTokens);
        res.put("totalTokens", promptTokens + completionTokens);
        res.put("topTools", topTools);
        return res;
    }

    private String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }
}
