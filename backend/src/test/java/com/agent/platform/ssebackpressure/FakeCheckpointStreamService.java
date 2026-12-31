package com.agent.platform.ssebackpressure;

import com.agent.platform.entity.AiCheckpointEvent;
import com.agent.platform.entity.AiCheckpointStream;
import com.agent.platform.service.CheckpointStreamService;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * In-memory subclass of {@link CheckpointStreamService} for SSE lifecycle tests: no database, no
 * Spring proxy. Mirrors the seq allocation / ownership / terminal-state rules of the real service.
 */
class FakeCheckpointStreamService extends CheckpointStreamService {

    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, AiCheckpointStream> streams = new ConcurrentHashMap<>();
    private final Map<String, List<AiCheckpointEvent>> events = new ConcurrentHashMap<>();
    private final AtomicInteger keyCounter = new AtomicInteger(0);
    final List<String> finishedStates = new CopyOnWriteArrayList<>();

    FakeCheckpointStreamService() {
        super(null, null, new ObjectMapper(), "test-node", 24, 200, false, 20000, 60);
    }

    @Override
    public synchronized String openStream(Long userId, Long sessionId, Long agentId, String traceId, Long userMessageId) {
        String key = "chk_test" + keyCounter.incrementAndGet();
        AiCheckpointStream row = new AiCheckpointStream();
        row.setCheckpointKey(key);
        row.setUserId(userId);
        row.setSessionId(sessionId);
        row.setAgentId(agentId);
        row.setTraceId(traceId);
        row.setState(STATE_STREAMING);
        row.setLastSeq(0);
        row.setLeaseOwner(getNodeId());
        row.setLeaseUntil(LocalDateTime.now().plusSeconds(60));
        row.setUserMessageId(userMessageId);
        row.setCreatedAt(LocalDateTime.now());
        row.setUpdatedAt(LocalDateTime.now());
        row.setExpireAt(LocalDateTime.now().plusHours(24));
        streams.put(key, row);
        events.put(key, new CopyOnWriteArrayList<>());
        return key;
    }

    @Override
    public synchronized int appendEvent(String checkpointKey, String eventName, Object payload) {
        AiCheckpointStream row = streams.get(checkpointKey);
        if (row == null || !ACTIVE_STATES.contains(row.getState())) {
            return -1;
        }
        int next = (row.getLastSeq() == null ? 0 : row.getLastSeq()) + 1;
        row.setLastSeq(next);
        AiCheckpointEvent ev = new AiCheckpointEvent();
        ev.setCheckpointKey(checkpointKey);
        ev.setUserId(row.getUserId());
        ev.setSessionId(row.getSessionId());
        ev.setSeq(next);
        ev.setEvent(eventName);
        try {
            ev.setPayloadJson(mapper.writeValueAsString(payload));
        } catch (Exception e) {
            ev.setPayloadJson("{}");
        }
        ev.setCreatedAt(LocalDateTime.now());
        events.get(checkpointKey).add(ev);
        return next;
    }

    @Override
    public synchronized AiCheckpointStream findOwned(String checkpointKey, Long userId) {
        AiCheckpointStream row = checkpointKey == null ? null : streams.get(checkpointKey);
        if (row == null || userId == null || !userId.equals(row.getUserId())) {
            return null;
        }
        return row;
    }

    @Override
    public synchronized List<AiCheckpointEvent> listEvents(String checkpointKey, Long userId, int afterSeq, int limit) {
        if (findOwned(checkpointKey, userId) == null) {
            return List.of();
        }
        int safeAfter = Math.max(0, afterSeq);
        int safeLimit = Math.min(500, Math.max(1, limit));
        List<AiCheckpointEvent> out = new ArrayList<>();
        for (AiCheckpointEvent ev : events.getOrDefault(checkpointKey, List.of())) {
            if (ev.getSeq() != null && ev.getSeq() > safeAfter) {
                out.add(ev);
                if (out.size() >= safeLimit) break;
            }
        }
        return out;
    }

    @Override
    public synchronized int finishStream(String checkpointKey, String targetState, String lastError) {
        AiCheckpointStream row = checkpointKey == null ? null : streams.get(checkpointKey);
        if (row == null || !ACTIVE_STATES.contains(row.getState())) {
            return 0;
        }
        row.setState(targetState);
        row.setLastError(lastError);
        row.setLeaseOwner(null);
        row.setLeaseUntil(null);
        finishedStates.add(targetState);
        return 1;
    }

    @Override
    public synchronized int updateAssistantMessageId(String checkpointKey, Long messageId) {
        AiCheckpointStream row = checkpointKey == null ? null : streams.get(checkpointKey);
        if (row == null || messageId == null) {
            return 0;
        }
        row.setAssistantMessageId(messageId);
        return 1;
    }

    @Override
    public synchronized int claimResume(String checkpointKey, Long userId, String claimerNode, long leaseSeconds) {
        AiCheckpointStream row = checkpointKey == null ? null : streams.get(checkpointKey);
        if (row == null || !userId.equals(row.getUserId())) {
            return 0;
        }
        String state = row.getState();
        boolean claimableState = STATE_STREAMING.equals(state) || STATE_SUSPENDED.equals(state)
                || STATE_RESUMING.equals(state);
        if (!claimableState) {
            return 0;
        }
        if (row.getLeaseOwner() != null && row.getLeaseUntil() != null
                && row.getLeaseUntil().isAfter(LocalDateTime.now())) {
            return 0;
        }
        row.setState(STATE_RESUMING);
        row.setLeaseOwner(claimerNode);
        row.setLeaseUntil(LocalDateTime.now().plusSeconds(Math.max(5, leaseSeconds)));
        row.setResumeMode("PREFIX_CONTINUE");
        return 1;
    }

    @Override
    public synchronized int renewLease(String checkpointKey, String ownerNode, long leaseSeconds) {
        AiCheckpointStream row = checkpointKey == null ? null : streams.get(checkpointKey);
        if (row == null || !STATE_RESUMING.equals(row.getState())
                || !getNodeId().equals(ownerNode) || !ownerNode.equals(row.getLeaseOwner())) {
            return 0;
        }
        row.setLeaseUntil(LocalDateTime.now().plusSeconds(Math.max(5, leaseSeconds)));
        return 1;
    }

    @Override
    public synchronized int releaseClaim(String checkpointKey, String ownerNode, String backState) {
        AiCheckpointStream row = checkpointKey == null ? null : streams.get(checkpointKey);
        if (row == null || !STATE_RESUMING.equals(row.getState()) || !ownerNode.equals(row.getLeaseOwner())) {
            return 0;
        }
        row.setState(backState == null ? STATE_SUSPENDED : backState);
        row.setLeaseOwner(null);
        row.setLeaseUntil(null);
        return 1;
    }

    @Override
    public synchronized List<AiCheckpointStream> listOwned(Long userId, int limit) {
        if (userId == null) {
            return List.of();
        }
        int safeLimit = Math.min(200, Math.max(1, limit));
        List<AiCheckpointStream> out = new ArrayList<>();
        for (AiCheckpointStream row : streams.values()) {
            if (userId.equals(row.getUserId())) {
                out.add(row);
                if (out.size() >= safeLimit) break;
            }
        }
        return out;
    }

    synchronized String stateOf(String checkpointKey) {
        AiCheckpointStream row = streams.get(checkpointKey);
        return row == null ? null : row.getState();
    }

    synchronized List<AiCheckpointEvent> eventsOf(String checkpointKey) {
        return new ArrayList<>(events.getOrDefault(checkpointKey, List.of()));
    }

    synchronized int lastSeqOf(String checkpointKey) {
        AiCheckpointStream row = streams.get(checkpointKey);
        return row == null || row.getLastSeq() == null ? 0 : row.getLastSeq();
    }
}
