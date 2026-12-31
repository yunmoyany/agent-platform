package com.agent.platform.service;

import com.agent.platform.entity.AiCheckpointEvent;
import com.agent.platform.entity.AiCheckpointStream;
import com.agent.platform.mapper.CheckpointEventMapper;
import com.agent.platform.mapper.CheckpointStreamMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Control plane + append-only event log for resumable SSE streams (P1: same-process disconnect
 * replay). Events are persisted before they are pushed to the client so a reconnecting client can
 * replay everything with {@code seq > lastSeq}.
 *
 * <p>All read/write paths carry {@code userId} ownership filters; the caller still re-verifies the
 * returned row belongs to the current user (defense in depth).</p>
 */
@Slf4j
@Service
public class CheckpointStreamService {

    public static final String STATE_STREAMING = "STREAMING";
    public static final String STATE_SUSPENDED = "SUSPENDED";
    public static final String STATE_RESUMING = "RESUMING";
    public static final String STATE_RESUMED = "RESUMED";
    public static final String STATE_RESUME_FAILED = "RESUME_FAILED";
    public static final String STATE_AUTO_EXPIRED = "AUTO_EXPIRED";
    public static final String STATE_STOPPED = "STOPPED";

    /** States in which new events may still be appended. */
    public static final Set<String> ACTIVE_STATES = Set.of(STATE_STREAMING, STATE_RESUMING);

    /** States after which a stream is terminal and never accepts new events. */
    public static final Set<String> TERMINAL_STATES = Set.of(
            STATE_RESUMED, STATE_RESUME_FAILED, STATE_AUTO_EXPIRED, STATE_STOPPED);

    private static final int MAX_PAYLOAD_CHARS = 8192;
    private static final int MAX_EVENT_NAME_CHARS = 32;
    private static final int MAX_ERROR_CHARS = 500;
    private static final int MAX_LIST_LIMIT = 500;

    private final CheckpointStreamMapper streamMapper;
    private final CheckpointEventMapper eventMapper;
    private final ObjectMapper objectMapper;

    private final String nodeId;
    private final long defaultTtlHours;
    private final int sweepBatchSize;
    private final int maxEvents;
    private final long leaseTtlSeconds;
    private final boolean enabled;

    public CheckpointStreamService(CheckpointStreamMapper streamMapper,
                                   CheckpointEventMapper eventMapper,
                                   ObjectMapper objectMapper,
                                   @Value("${spring.application.name:agent-platform}") String appName,
                                   @Value("${app.checkpoint.ttl-hours:24}") long defaultTtlHours,
                                   @Value("${app.checkpoint.sweep-batch-size:200}") int sweepBatchSize,
                                   @Value("${app.checkpoint.enabled:true}") boolean enabled,
                                   @Value("${app.checkpoint.stream-max-events:20000}") int maxEvents,
                                   @Value("${app.checkpoint.stream-lease-ttl-seconds:60}") long leaseTtlSeconds) {
        this.streamMapper = streamMapper;
        this.eventMapper = eventMapper;
        this.objectMapper = objectMapper;
        this.nodeId = (appName == null || appName.isBlank() ? "agent-platform" : appName)
                + "-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        this.defaultTtlHours = Math.max(1, defaultTtlHours);
        this.sweepBatchSize = Math.max(1, sweepBatchSize);
        this.enabled = enabled;
        this.maxEvents = Math.max(10, maxEvents);
        this.leaseTtlSeconds = Math.max(5, leaseTtlSeconds);
    }

    public String getNodeId() {
        return nodeId;
    }

    /**
     * Creates a new stream checkpoint in {@code STREAMING} state owned by this node and returns its
     * public key ({@code chk_ + 24 hex}).
     */
    public String openStream(Long userId, Long sessionId, Long agentId, String traceId, Long userMessageId) {
        LocalDateTime now = LocalDateTime.now();
        AiCheckpointStream row = new AiCheckpointStream();
        row.setCheckpointKey("chk_" + UUID.randomUUID().toString().replace("-", "").substring(0, 24));
        row.setUserId(userId);
        row.setSessionId(sessionId);
        row.setAgentId(agentId);
        row.setTraceId(traceId);
        row.setState(STATE_STREAMING);
        row.setLastSeq(0);
        row.setLeaseOwner(nodeId);
        row.setLeaseUntil(now.plusSeconds(leaseTtlSeconds));
        row.setUserMessageId(userMessageId);
        row.setCreatedAt(now);
        row.setUpdatedAt(now);
        row.setExpireAt(now.plusHours(defaultTtlHours));
        streamMapper.insert(row);
        return row.getCheckpointKey();
    }

    /**
     * Appends one SSE event for the given stream, allocating the next monotonic {@code seq} under a
     * row lock (single transaction). Returns the assigned seq, or {@code -1} when the stream is
     * missing, terminal, not leased by this node, or the per-stream event cap has been reached.
     */
    @Transactional
    public int appendEvent(String checkpointKey, String eventName, Object payload) {
        if (checkpointKey == null || checkpointKey.isBlank()) {
            return -1;
        }
        AiCheckpointStream row = streamMapper.selectForUpdate(checkpointKey);
        if (row == null || !nodeId.equals(row.getLeaseOwner()) || !ACTIVE_STATES.contains(row.getState())) {
            return -1;
        }
        int current = row.getLastSeq() == null ? 0 : row.getLastSeq();
        int nextSeq = current + 1;
        if (nextSeq > maxEvents) {
            streamMapper.update(null, Wrappers.<AiCheckpointStream>lambdaUpdate()
                    .eq(AiCheckpointStream::getCheckpointKey, checkpointKey)
                    .set(AiCheckpointStream::getState, STATE_RESUME_FAILED)
                    .set(AiCheckpointStream::getLastError, "event limit exceeded")
                    .set(AiCheckpointStream::getLeaseOwner, null)
                    .set(AiCheckpointStream::getLeaseUntil, null)
                    .set(AiCheckpointStream::getUpdatedAt, LocalDateTime.now()));
            return -1;
        }

        LocalDateTime now = LocalDateTime.now();
        streamMapper.update(null, Wrappers.<AiCheckpointStream>lambdaUpdate()
                .eq(AiCheckpointStream::getCheckpointKey, checkpointKey)
                .eq(AiCheckpointStream::getLeaseOwner, nodeId)
                .set(AiCheckpointStream::getLastSeq, nextSeq)
                .set(AiCheckpointStream::getLeaseUntil, now.plusSeconds(leaseTtlSeconds))
                .set(AiCheckpointStream::getUpdatedAt, now));

        AiCheckpointEvent ev = new AiCheckpointEvent();
        ev.setCheckpointKey(checkpointKey);
        ev.setUserId(row.getUserId());
        ev.setSessionId(row.getSessionId());
        ev.setSeq(nextSeq);
        ev.setEvent(truncate(eventName, MAX_EVENT_NAME_CHARS));
        ev.setPayloadJson(serializePayload(payload));
        ev.setCreatedAt(now);
        eventMapper.insert(ev);
        return nextSeq;
    }

    /** Returns the stream row if it exists and is owned by {@code userId}; otherwise null. */
    public AiCheckpointStream findOwned(String checkpointKey, Long userId) {
        if (checkpointKey == null || checkpointKey.isBlank() || userId == null) {
            return null;
        }
        AiCheckpointStream row = streamMapper.selectOne(Wrappers.<AiCheckpointStream>lambdaQuery()
                .eq(AiCheckpointStream::getCheckpointKey, checkpointKey)
                .eq(AiCheckpointStream::getUserId, userId)
                .last("LIMIT 1"));
        if (row == null || !userId.equals(row.getUserId())) {
            return null;
        }
        return row;
    }

    /**
     * Loads persisted events with {@code seq > afterSeq} for a stream owned by {@code userId},
     * ordered ascending and bounded by {@code limit} (clamped to 1..500).
     */
    public List<AiCheckpointEvent> listEvents(String checkpointKey, Long userId, int afterSeq, int limit) {
        AiCheckpointStream row = findOwned(checkpointKey, userId);
        if (row == null) {
            return List.of();
        }
        int safeAfter = Math.max(0, afterSeq);
        int safeLimit = Math.min(MAX_LIST_LIMIT, Math.max(1, limit));
        return eventMapper.selectList(Wrappers.<AiCheckpointEvent>lambdaQuery()
                .eq(AiCheckpointEvent::getCheckpointKey, checkpointKey)
                .eq(AiCheckpointEvent::getUserId, userId)
                .gt(AiCheckpointEvent::getSeq, safeAfter)
                .orderByAsc(AiCheckpointEvent::getSeq)
                .last("LIMIT " + safeLimit));
    }

    /**
     * Marks an active stream terminal (or suspended) when its owner finishes / is stopped. Never
     * overwrites an already-terminal row. Returns the number of affected rows.
     */
    public int finishStream(String checkpointKey, String targetState, String lastError) {
        if (checkpointKey == null || checkpointKey.isBlank()) {
            return 0;
        }
        LocalDateTime now = LocalDateTime.now();
        return streamMapper.update(null, Wrappers.<AiCheckpointStream>lambdaUpdate()
                .eq(AiCheckpointStream::getCheckpointKey, checkpointKey)
                .in(AiCheckpointStream::getState, ACTIVE_STATES)
                .set(AiCheckpointStream::getState, targetState)
                .set(AiCheckpointStream::getLastError, truncate(lastError, MAX_ERROR_CHARS))
                .set(AiCheckpointStream::getLeaseOwner, null)
                .set(AiCheckpointStream::getLeaseUntil, null)
                .set(AiCheckpointStream::getUpdatedAt, now));
    }

    public int updateAssistantMessageId(String checkpointKey, Long messageId) {
        if (checkpointKey == null || messageId == null) {
            return 0;
        }
        return streamMapper.update(null, Wrappers.<AiCheckpointStream>lambdaUpdate()
                .eq(AiCheckpointStream::getCheckpointKey, checkpointKey)
                .set(AiCheckpointStream::getAssistantMessageId, messageId)
                .set(AiCheckpointStream::getUpdatedAt, LocalDateTime.now()));
    }

    /**
     * P2 cross-instance resume claim (CAS): moves a claimable stream row ({@code STREAMING}/
     * {@code SUSPENDED}/{@code RESUMING} whose lease is absent or expired) into {@code RESUMING}
     * owned by {@code claimerNode}. Returns 1 on success, 0 when the row is missing, foreign, in a
     * terminal state, or its lease is still held by another (possibly live) node.
     */
    public int claimResume(String checkpointKey, Long userId, String claimerNode, long leaseSeconds) {
        if (checkpointKey == null || checkpointKey.isBlank() || userId == null || claimerNode == null) {
            return 0;
        }
        LocalDateTime now = LocalDateTime.now();
        return streamMapper.update(null, Wrappers.<AiCheckpointStream>lambdaUpdate()
                .eq(AiCheckpointStream::getCheckpointKey, checkpointKey)
                .eq(AiCheckpointStream::getUserId, userId)
                .in(AiCheckpointStream::getState, STATE_STREAMING, STATE_SUSPENDED, STATE_RESUMING)
                .and(w -> w.isNull(AiCheckpointStream::getLeaseOwner)
                        .or().lt(AiCheckpointStream::getLeaseUntil, now))
                .set(AiCheckpointStream::getState, STATE_RESUMING)
                .set(AiCheckpointStream::getLeaseOwner, claimerNode)
                .set(AiCheckpointStream::getLeaseUntil, now.plusSeconds(Math.max(5, leaseSeconds)))
                .set(AiCheckpointStream::getResumeMode, "PREFIX_CONTINUE")
                .set(AiCheckpointStream::getUpdatedAt, now));
    }

    /** Extends the lease of a {@code RESUMING} row owned by {@code ownerNode} (heartbeat). */
    public int renewLease(String checkpointKey, String ownerNode, long leaseSeconds) {
        if (checkpointKey == null || checkpointKey.isBlank() || ownerNode == null) {
            return 0;
        }
        return streamMapper.update(null, Wrappers.<AiCheckpointStream>lambdaUpdate()
                .eq(AiCheckpointStream::getCheckpointKey, checkpointKey)
                .eq(AiCheckpointStream::getLeaseOwner, ownerNode)
                .eq(AiCheckpointStream::getState, STATE_RESUMING)
                .set(AiCheckpointStream::getLeaseUntil, LocalDateTime.now().plusSeconds(Math.max(5, leaseSeconds)))
                .set(AiCheckpointStream::getUpdatedAt, LocalDateTime.now()));
    }

    /**
     * Gives a {@code RESUMING} claim back ({@code backState}, typically {@code SUSPENDED}) when the
     * resuming node could not start the continuation (e.g. session turn lock contention). Only the
     * current claim owner can release; terminal rows are never touched.
     */
    public int releaseClaim(String checkpointKey, String ownerNode, String backState) {
        if (checkpointKey == null || checkpointKey.isBlank() || ownerNode == null) {
            return 0;
        }
        return streamMapper.update(null, Wrappers.<AiCheckpointStream>lambdaUpdate()
                .eq(AiCheckpointStream::getCheckpointKey, checkpointKey)
                .eq(AiCheckpointStream::getLeaseOwner, ownerNode)
                .eq(AiCheckpointStream::getState, STATE_RESUMING)
                .set(AiCheckpointStream::getState, backState == null ? STATE_SUSPENDED : backState)
                .set(AiCheckpointStream::getLeaseOwner, null)
                .set(AiCheckpointStream::getLeaseUntil, null)
                .set(AiCheckpointStream::getUpdatedAt, LocalDateTime.now()));
    }

    /**
     * Lists the caller's stream checkpoint rows, newest first, bounded by {@code limit}
     * (clamped to 1..200). Used by the recovery center listing endpoint.
     */
    public List<AiCheckpointStream> listOwned(Long userId, int limit) {
        if (userId == null) {
            return List.of();
        }
        int safeLimit = Math.min(200, Math.max(1, limit));
        List<AiCheckpointStream> rows = streamMapper.selectList(Wrappers.<AiCheckpointStream>lambdaQuery()
                .eq(AiCheckpointStream::getUserId, userId)
                .orderByDesc(AiCheckpointStream::getId)
                .last("LIMIT " + safeLimit));
        if (rows == null) {
            return List.of();
        }
        for (AiCheckpointStream row : rows) {
            if (row != null && !userId.equals(row.getUserId())) {
                return List.of();
            }
        }
        return rows;
    }

    /**
     * Marks stale leased streams ({@code STREAMING}/{@code RESUMING} whose lease expired) as
     * {@code SUSPENDED} and deletes expired stream rows together with their event logs.
     */
    @Scheduled(fixedDelayString = "${app.checkpoint.sweep-interval-ms:300000}")
    public void sweepStreams() {
        if (!enabled) {
            return;
        }
        LocalDateTime now = LocalDateTime.now();
        try {
            streamMapper.update(null, Wrappers.<AiCheckpointStream>lambdaUpdate()
                    .in(AiCheckpointStream::getState, ACTIVE_STATES)
                    .lt(AiCheckpointStream::getLeaseUntil, now)
                    .set(AiCheckpointStream::getState, STATE_SUSPENDED)
                    .set(AiCheckpointStream::getLeaseOwner, null)
                    .set(AiCheckpointStream::getLeaseUntil, null)
                    .set(AiCheckpointStream::getUpdatedAt, now));

            List<AiCheckpointStream> expired = streamMapper.selectList(
                    Wrappers.<AiCheckpointStream>lambdaQuery()
                            .select(AiCheckpointStream::getCheckpointKey, AiCheckpointStream::getState)
                            .lt(AiCheckpointStream::getExpireAt, now)
                            .last("LIMIT " + sweepBatchSize));
            if (expired == null || expired.isEmpty()) {
                return;
            }
            List<String> keys = expired.stream().map(AiCheckpointStream::getCheckpointKey).toList();
            eventMapper.delete(Wrappers.<AiCheckpointEvent>lambdaQuery()
                    .in(AiCheckpointEvent::getCheckpointKey, keys));
            streamMapper.delete(Wrappers.<AiCheckpointStream>lambdaQuery()
                    .in(AiCheckpointStream::getCheckpointKey, keys));
        } catch (Exception e) {
            log.warn("Checkpoint stream sweep failed: {}", e.getMessage());
        }
    }

    private String serializePayload(Object payload) {
        String json;
        try {
            json = payload == null ? "{}" : objectMapper.writeValueAsString(payload);
        } catch (Exception e) {
            json = "{\"error\":\"payload_serialization_failed\"}";
        }
        if (json.length() > MAX_PAYLOAD_CHARS) {
            return "{\"truncated\":true}";
        }
        return json;
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
