package com.agent.platform.tool;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.common.ErrorTextSanitizer;
import com.agent.platform.common.ToolParamMasker;
import com.agent.platform.service.HitlApprovalService;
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
 *   1. Emits real-time `tool_start` and `tool_end` SSE events
 *   2. Enforces Human-in-the-Loop (HITL) approval for high-risk tools (`approval_required` -> suspend -> `approval_resolved`)
 *   3. Persists audit records into `ai_tool_log` & message history snapshots
 */
@Slf4j
public class ObservableToolCallback implements ToolCallback {

    private final ToolCallback delegate;
    private final String toolSource;
    private final boolean requireApproval;
    private final ToolExecutionContext ctx;
    private final ToolLogService toolLogService;
    private final HitlApprovalService hitlApprovalService;

    public ObservableToolCallback(ToolCallback delegate,
                                  String toolSource,
                                  boolean requireApproval,
                                  ToolExecutionContext ctx,
                                  ToolLogService toolLogService,
                                  HitlApprovalService hitlApprovalService) {
        this.delegate = delegate;
        this.toolSource = toolSource;
        this.requireApproval = requireApproval;
        this.ctx = ctx;
        this.toolLogService = toolLogService;
        this.hitlApprovalService = hitlApprovalService;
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
        startEvent.put("params", maskedParams(safeInput, 500));
        startEvent.put("requireApproval", requireApproval);
        ctx.emit("tool_start", startEvent);

        // Human-in-the-Loop (HITL) Gate for high-risk tools
        if (requireApproval && hitlApprovalService != null) {
            String approvalId = hitlApprovalService.createPending(
                    ctx.getUserId(), ctx.getSessionId(), ctx.getTraceId(), toolName, toolSource, safeInput);
            ctx.addApprovalId(approvalId);
            Map<String, Object> aprEvent = new LinkedHashMap<>();
            aprEvent.put("approvalId", approvalId);
            aprEvent.put("callId", callId);
            aprEvent.put("toolName", toolName);
            aprEvent.put("source", toolSource);
            aprEvent.put("params", maskedParams(safeInput, 1000));
            aprEvent.put("timeoutSeconds", HitlApprovalService.DEFAULT_TIMEOUT_SECONDS);
            HitlApprovalService.ApprovalDecision decision;
            try {
                ctx.emit("approval_required", aprEvent);
                decision = hitlApprovalService.awaitDecision(
                        approvalId, HitlApprovalService.DEFAULT_TIMEOUT_SECONDS);
            } catch (RuntimeException ex) {
                hitlApprovalService.cancelPending(approvalId);
                throw ex;
            } finally {
                ctx.removeApprovalId(approvalId);
            }

            Map<String, Object> resolvedEvent = new LinkedHashMap<>();
            resolvedEvent.put("approvalId", approvalId);
            resolvedEvent.put("callId", callId);
            resolvedEvent.put("status", decision.getStatus());
            resolvedEvent.put("note", decision.getNote());
            ctx.emit("approval_resolved", resolvedEvent);

            if (!decision.isApproved()) {
                long costMs = System.currentTimeMillis() - start;
                String reason = (decision.getNote() == null || decision.getNote().isBlank())
                        ? "用户拒绝执行该高危工具" : decision.getNote();

                Map<String, Object> endEvent = new LinkedHashMap<>();
                endEvent.put("callId", callId);
                endEvent.put("toolName", toolName);
                endEvent.put("source", toolSource);
                endEvent.put("status", decision.getStatus());
                endEvent.put("errorMessage", reason);
                endEvent.put("costTimeMs", costMs);
                ctx.emit("tool_end", endEvent);

                ctx.recordToolCall(new ToolExecutionContext.ToolCallRecord(
                        callId, toolName, toolSource, maskedParams(safeInput, 1000), "", decision.getStatus(), reason, costMs));
                toolLogService.record(ctx.getUserId(), ctx.getSessionId(), null, ctx.getTraceId(),
                        toolName, toolSource, safeInput, null, decision.getStatus(), reason, costMs);

                return "人工审批未通过（" + decision.getStatus() + "）：" + reason + "。请尊重用户决定，不要重复调用该工具。";
            }
        }

        ToolContextHolder.bind(ctx.getUserId());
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
                    callId, toolName, toolSource, maskedParams(safeInput, 1000), preview, "SUCCESS", null, costMs));

            toolLogService.record(ctx.getUserId(), ctx.getSessionId(), null, ctx.getTraceId(),
                    toolName, toolSource, safeInput, result, "SUCCESS", null, costMs);

            return result;
        } catch (Exception e) {
            long costMs = System.currentTimeMillis() - start;
            String prefix = classifyErrorPrefix(e);
            String errMsg;
            if (e instanceof BusinessException) {
                errMsg = ErrorTextSanitizer.scrubSensitive(e.getMessage(), "业务处理异常，请稍后重试");
            } else if (e instanceof InterruptedException || e instanceof java.util.concurrent.TimeoutException
                    || e.getClass().getSimpleName().contains("Timeout")) {
                errMsg = "执行超时或被中断（详情已记录服务端日志）";
            } else {
                // Generic exception messages often carry JDBC URLs, SQL snippets, internal IPs/ports or local paths.
                errMsg = "内部执行异常（详情已记录服务端日志），请稍后重试或换一种方式提问";
            }
            errMsg = truncate(errMsg, 400);
            // Full stack trace stays in server logs only; SSE, tool logs, chat snapshots and LLM see only the sanitized summary.
            log.warn("Tool execution failed [{}] type={}: {}", toolName, e.getClass().getSimpleName(), e);

            Map<String, Object> endEvent = new LinkedHashMap<>();
            endEvent.put("callId", callId);
            endEvent.put("toolName", toolName);
            endEvent.put("source", toolSource);
            endEvent.put("status", "ERROR");
            endEvent.put("errorMessage", errMsg);
            endEvent.put("costTimeMs", costMs);
            ctx.emit("tool_end", endEvent);

            ctx.recordToolCall(new ToolExecutionContext.ToolCallRecord(
                    callId, toolName, toolSource, maskedParams(safeInput, 1000), "", "ERROR", errMsg, costMs));

            toolLogService.record(ctx.getUserId(), ctx.getSessionId(), null, ctx.getTraceId(),
                    toolName, toolSource, safeInput, null, "ERROR", errMsg, costMs);

            return prefix + " 工具执行失败: " + errMsg;
        } finally {
            ToolContextHolder.clear();
        }
    }

    private String classifyErrorPrefix(Exception e) {
        if (e instanceof InterruptedException) {
            return "[TIMEOUT]";
        }
        if (e instanceof BusinessException be) {
            ErrorCode ec = be.getErrorCode();
            if (ec == ErrorCode.MCP_ERROR) return "[MCP_ERROR]";
            if (ec == ErrorCode.EMBEDDING_ERROR) return "[EMBEDDING_ERROR]";
            if (ec == ErrorCode.RAG_ERROR) return "[RAG_ERROR]";
            if (ec == ErrorCode.MODEL_ERROR) return "[MODEL_ERROR]";
        }
        return "[TOOL_ERROR]";
    }

    /** Params published to SSE / session snapshots: masked first, then code-point-safe truncated. */
    private String maskedParams(String input, int max) {
        return ToolParamMasker.maskAndTruncate(input, max);
    }

    private String truncate(String s, int max) {
        if (s == null) return "";
        if (s.length() <= max) return s;
        int end = s.offsetByCodePoints(0, max);
        return s.substring(0, end) + "...";
    }
}
