package com.agent.platform.tool;

import com.agent.platform.service.ToolLogService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Decorator around any Spring AI ToolCallback (Built-in / RAG / MCP) that:
 *   1. Emits real-time `tool_start` and `tool_end` SSE events to the frontend
 *   2. Captures structured execution records for message history replay
 *   3. Persists audit records into `ai_tool_log`
 */
@Slf4j
public class ObservableToolCallback implements ToolCallback {

    private final ToolCallback delegate;
    private final String toolSource;
    private final ToolExecutionContext ctx;
    private final ToolLogService toolLogService;

    public ObservableToolCallback(ToolCallback delegate,
                                  String toolSource,
                                  ToolExecutionContext ctx,
                                  ToolLogService toolLogService) {
        this.delegate = delegate;
        this.toolSource = toolSource;
        this.ctx = ctx;
        this.toolLogService = toolLogService;
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return delegate.getToolDefinition();
    }

    @Override
    public ToolMetadata getToolMetadata() {
        return delegate.getToolMetadata();
    }

    @Override
    public String call(String toolInput) {
        String callId = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        String toolName = delegate.getToolDefinition().name();
        String safeInput = toolInput == null ? "{}" : toolInput;
        long start = System.currentTimeMillis();

        Map<String, Object> startEvent = new LinkedHashMap<>();
        startEvent.put("callId", callId);
        startEvent.put("toolName", toolName);
        startEvent.put("source", toolSource);
        startEvent.put("params", truncate(safeInput, 500));
        ctx.emit("tool_start", startEvent);

        try {
            String result = delegate.call(toolInput);
            long costMs = System.currentTimeMillis() - start;
            String preview = truncate(result, 600);

            Map<String, Object> endEvent = new LinkedHashMap<>();
            endEvent.put("callId", callId);
            endEvent.put("toolName", toolName);
            endEvent.put("source", toolSource);
            endEvent.put("status", "SUCCESS");
            endEvent.put("resultPreview", preview);
            endEvent.put("costTimeMs", costMs);
            ctx.emit("tool_end", endEvent);

            ctx.recordToolCall(new ToolExecutionContext.ToolCallRecord(
                    callId, toolName, toolSource, truncate(safeInput, 1000), preview, "SUCCESS", null, costMs));

            toolLogService.record(ctx.getUserId(), ctx.getSessionId(), null, ctx.getTraceId(),
                    toolName, toolSource, safeInput, result, "SUCCESS", null, costMs);

            return result;
        } catch (Exception e) {
            long costMs = System.currentTimeMillis() - start;
            String errMsg = truncate(e.getMessage(), 400);
            log.warn("Tool execution failed [{}]: {}", toolName, errMsg);

            Map<String, Object> endEvent = new LinkedHashMap<>();
            endEvent.put("callId", callId);
            endEvent.put("toolName", toolName);
            endEvent.put("source", toolSource);
            endEvent.put("status", "ERROR");
            endEvent.put("errorMessage", errMsg);
            endEvent.put("costTimeMs", costMs);
            ctx.emit("tool_end", endEvent);

            ctx.recordToolCall(new ToolExecutionContext.ToolCallRecord(
                    callId, toolName, toolSource, truncate(safeInput, 1000), "", "ERROR", errMsg, costMs));

            toolLogService.record(ctx.getUserId(), ctx.getSessionId(), null, ctx.getTraceId(),
                    toolName, toolSource, safeInput, null, "ERROR", errMsg, costMs);

            return "工具执行失败: " + errMsg;
        }
    }

    private String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }
}
