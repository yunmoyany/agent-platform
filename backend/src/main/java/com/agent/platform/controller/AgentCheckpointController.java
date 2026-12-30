package com.agent.platform.controller;

import com.agent.platform.common.Result;
import com.agent.platform.entity.AiAgentCheckpoint;
import com.agent.platform.security.SecurityUtils;
import com.agent.platform.service.AgentCheckpointService;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * Read-only / resume endpoints for persisted Agent Checkpoints.
 * All routes sit behind the default JWT {@code anyRequest().authenticated()} chain;
 * every query is scoped to {@link SecurityUtils#currentUserId()}.
 */
@RestController
@RequestMapping("/api/checkpoints")
public class AgentCheckpointController {

    private final AgentCheckpointService checkpointService;

    public AgentCheckpointController(AgentCheckpointService checkpointService) {
        this.checkpointService = checkpointService;
    }

    /** List the current user's checkpoints, newest first (limit clamped to 1..100). */
    @GetMapping
    public Result<List<AiAgentCheckpoint>> list(@RequestParam(required = false) String state,
                                                @RequestParam(required = false) Integer limit) {
        return Result.ok(checkpointService.listMine(SecurityUtils.currentUserId(), state, limit));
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
}
