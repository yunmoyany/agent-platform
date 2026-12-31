package com.agent.platform.controller;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.common.Result;
import com.agent.platform.entity.AiAgentCheckpoint;
import com.agent.platform.entity.AiCheckpointEvent;
import com.agent.platform.entity.AiCheckpointStream;
import com.agent.platform.security.SecurityUtils;
import com.agent.platform.service.AgentCheckpointService;
import com.agent.platform.service.CheckpointStreamService;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Read-only / resume endpoints for persisted Agent Checkpoints.
 * All routes sit behind the default JWT {@code anyRequest().authenticated()} chain;
 * every query is scoped to {@link SecurityUtils#currentUserId()}.
 */
@Slf4j
@RestController
@RequestMapping("/api/checkpoints")
public class AgentCheckpointController {

    private static final int DEFAULT_EVENT_LIMIT = 200;
    private static final int MAX_EVENT_LIMIT = 500;
    /** Same pattern as {@link AiCheckpointEvent#getCreatedAt()} so event views match SSE replay JSON. */
    private static final DateTimeFormatter EVENT_TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");

    private final AgentCheckpointService checkpointService;
    private final CheckpointStreamService streamService;
    private final ObjectMapper objectMapper;

    /** Backward-compatible wiring used by existing standalone MockMvc tests. */
    public AgentCheckpointController(AgentCheckpointService checkpointService) {
        this(checkpointService, null, null);
    }

    @Autowired
    public AgentCheckpointController(AgentCheckpointService checkpointService,
                                     CheckpointStreamService streamService,
                                     ObjectMapper objectMapper) {
        this.checkpointService = checkpointService;
        this.streamService = streamService;
        this.objectMapper = objectMapper;
    }

    /** List the current user's checkpoints, newest first (limit clamped to 1..100). */
    @GetMapping
    public Result<List<AiAgentCheckpoint>> list(@RequestParam(required = false) String state,
                                                @RequestParam(required = false) Integer limit) {
        return Result.ok(checkpointService.listMine(SecurityUtils.currentUserId(), state, limit));
    }

    /**
     * Lists the current user's stream checkpoints (long-running SSE resume control rows), newest
     * first, for the recovery center view. Only safe display fields are exposed.
     */
    @GetMapping("/streams")
    public Result<List<Map<String, Object>>> streams(@RequestParam(required = false, defaultValue = "50") Integer limit) {
        int safeLimit = limit == null ? 50 : Math.min(200, Math.max(1, limit));
        List<AiCheckpointStream> rows = streamService == null
                ? List.of()
                : streamService.listOwned(SecurityUtils.currentUserId(), safeLimit);
        List<Map<String, Object>> views = new ArrayList<>();
        if (rows != null) {
            for (AiCheckpointStream r : rows) {
                if (r == null) continue;
                Map<String, Object> view = new LinkedHashMap<>();
                view.put("checkpointKey", r.getCheckpointKey());
                view.put("sessionId", r.getSessionId());
                view.put("agentId", r.getAgentId());
                view.put("state", r.getState());
                view.put("lastSeq", r.getLastSeq());
                view.put("assistantMessageId", r.getAssistantMessageId());
                view.put("resumeMode", r.getResumeMode());
                view.put("lastError", r.getLastError());
                view.put("createdAt", r.getCreatedAt() == null ? null : r.getCreatedAt().format(EVENT_TIME_FORMAT));
                view.put("updatedAt", r.getUpdatedAt() == null ? null : r.getUpdatedAt().format(EVENT_TIME_FORMAT));
                view.put("expireAt", r.getExpireAt() == null ? null : r.getExpireAt().format(EVENT_TIME_FORMAT));
                views.add(view);
            }
        }
        return Result.ok(views);
    }

    /** Get a single owned checkpoint. */
    @GetMapping("/{checkpointKey}")
    public Result<AiAgentCheckpoint> get(@PathVariable String checkpointKey) {
        return Result.ok(checkpointService.getMine(SecurityUtils.currentUserId(), checkpointKey));
    }

    /** Resume an approved checkpoint (one-shot CAS claim inside the service). */
    @PostMapping("/{checkpointKey}/resume")
    public Result<Map<String, Object>> resume(@PathVariable String checkpointKey) {
        return Result.ok(checkpointService.resumeApproved(SecurityUtils.currentUserId(), checkpointKey));
    }

    /**
     * Paged read of persisted SSE events for an owned stream checkpoint: events with
     * {@code seq > afterSeq}, ascending, {@code limit} clamped to 1..500 (default 200).
     * Non-owned or unknown keys map to 404 without distinguishing the two. Each item exposes only
     * safe display fields ({@code seq}, {@code event}, parsed {@code data}, {@code createdAt}).
     */
    @GetMapping("/{checkpointKey}/events")
    public Result<List<Map<String, Object>>> events(@PathVariable String checkpointKey,
                                                    @RequestParam(required = false, defaultValue = "0") Integer afterSeq,
                                                    @RequestParam(required = false, defaultValue = "200") Integer limit) {
        Long userId = SecurityUtils.currentUserId();
        if (streamService == null || streamService.findOwned(checkpointKey, userId) == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "事件流不存在或无权访问");
        }
        int safeAfterSeq = afterSeq == null ? 0 : Math.max(0, afterSeq);
        int safeLimit = limit == null ? DEFAULT_EVENT_LIMIT : Math.min(MAX_EVENT_LIMIT, Math.max(1, limit));
        List<AiCheckpointEvent> events = streamService.listEvents(checkpointKey, userId, safeAfterSeq, safeLimit);
        List<Map<String, Object>> views = new ArrayList<>();
        if (events != null) {
            for (AiCheckpointEvent ev : events) {
                if (ev == null) {
                    continue;
                }
                Map<String, Object> view = new LinkedHashMap<>();
                view.put("seq", ev.getSeq());
                view.put("event", ev.getEvent());
                view.put("data", parseData(ev.getPayloadJson()));
                view.put("createdAt", ev.getCreatedAt() == null ? null : ev.getCreatedAt().format(EVENT_TIME_FORMAT));
                views.add(view);
            }
        }
        return Result.ok(views);
    }

    /**
     * Deserializes the stored payload JSON into plain maps/lists/scalars. Falls back to the raw
     * string when the payload is blank or not valid JSON (never throws to the caller).
     */
    private Object parseData(String payloadJson) {
        if (payloadJson == null || payloadJson.isBlank() || objectMapper == null) {
            return payloadJson;
        }
        try {
            return objectMapper.readValue(payloadJson, Object.class);
        } catch (Exception e) {
            log.debug("Checkpoint event payload is not valid JSON, returning raw string: {}", e.getMessage());
            return payloadJson;
        }
    }
}
