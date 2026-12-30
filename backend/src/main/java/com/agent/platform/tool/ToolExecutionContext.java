package com.agent.platform.tool;

import com.agent.platform.service.HybridSearchFusion;
import lombok.AllArgsConstructor;
import lombok.Data;
import org.springframework.http.codec.ServerSentEvent;
import reactor.core.publisher.Sinks;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Per-turn thread-safe observability context shared between the SSE stream and any tool callbacks
 * executed across Reactor/Spring AI worker threads.
 */
public class ToolExecutionContext {

    private final Long userId;
    private final Long sessionId;
    private final String traceId;
    private final Sinks.Many<ServerSentEvent<Object>> sink;
    private final List<ToolCallRecord> toolCalls = new CopyOnWriteArrayList<>();
    private final List<HybridSearchFusion.FusedHit> citations = new CopyOnWriteArrayList<>();
    /** Approval ids currently suspended in this turn (removed as soon as the decision resolves). */
    private final Set<String> pendingApprovalIds = ConcurrentHashMap.newKeySet();

    public ToolExecutionContext(Long userId, Long sessionId, String traceId,
                                Sinks.Many<ServerSentEvent<Object>> sink) {
        this.userId = userId;
        this.sessionId = sessionId;
        this.traceId = traceId;
        this.sink = sink;
    }

    public Long getUserId() { return userId; }
    public Long getSessionId() { return sessionId; }
    public String getTraceId() { return traceId; }
    public List<ToolCallRecord> getToolCalls() { return toolCalls; }
    public List<HybridSearchFusion.FusedHit> getCitations() { return citations; }
    public Set<String> getPendingApprovalIds() { return pendingApprovalIds; }

    public void addApprovalId(String approvalId) {
        if (approvalId != null) {
            pendingApprovalIds.add(approvalId);
        }
    }

    public void removeApprovalId(String approvalId) {
        if (approvalId != null) {
            pendingApprovalIds.remove(approvalId);
        }
    }

    public void emit(String eventName, Object data) {
        sink.tryEmitNext(ServerSentEvent.builder()
                .event(eventName)
                .data(data)
                .build());
    }

    public void recordCitations(List<HybridSearchFusion.FusedHit> hits) {
        if (hits == null || hits.isEmpty()) return;
        citations.addAll(hits);
        emit("citation", Map.of("hits", hits));
    }

    public void recordToolCall(ToolCallRecord record) {
        toolCalls.add(record);
    }

    @Data
    @AllArgsConstructor
    public static class ToolCallRecord {
        private String callId;
        private String toolName;
        private String source;
        private String params;
        private String resultPreview;
        private String status;
        private String errorMessage;
        private long costTimeMs;
    }
}
