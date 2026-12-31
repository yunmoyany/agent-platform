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
import java.util.function.BiFunction;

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
    /**
     * Optional SSE event persistence hook: receives {@code (eventName, payload)} and returns the
     * assigned stream sequence number (or null/-1 when persistence is disabled/unavailable). When
     * present the resulting {@link ServerSentEvent} carries a standard SSE {@code id: <seq>}.
     */
    private volatile BiFunction<String, Object, Integer> eventPublisher;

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

    public void setEventPublisher(BiFunction<String, Object, Integer> eventPublisher) {
        this.eventPublisher = eventPublisher;
    }

    /**
     * Completes the live SSE sink so subscribed clients see a clean EOF. Safe to call multiple
     * times and from any thread (used by explicit stream stop).
     */
    public void complete() {
        sink.tryEmitComplete();
    }

    /**
     * Synchronized so the persist-then-push order (and therefore the assigned {@code seq} order)
     * is preserved even when a tool callback thread and the model stream thread emit concurrently.
     */
    public synchronized void emit(String eventName, Object data) {
        Integer seq = null;
        BiFunction<String, Object, Integer> publisher = this.eventPublisher;
        if (publisher != null) {
            try {
                seq = publisher.apply(eventName, data);
            } catch (Exception ignored) {
                // Event persistence is best-effort: never break live SSE delivery because the log failed.
            }
        }
        ServerSentEvent.Builder<Object> builder = ServerSentEvent.builder()
                .event(eventName)
                .data(data);
        if (seq != null && seq > 0) {
            builder.id(String.valueOf(seq));
        }
        sink.tryEmitNext(builder.build());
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
