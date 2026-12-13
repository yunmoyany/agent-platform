package com.agent.platform.controller;

import com.agent.platform.common.Result;
import com.agent.platform.entity.AiMessage;
import com.agent.platform.entity.AiSession;
import com.agent.platform.security.SecurityUtils;
import com.agent.platform.service.HistoryService;
import lombok.Data;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/session")
public class SessionController {

    private final HistoryService historyService;

    public SessionController(HistoryService historyService) {
        this.historyService = historyService;
    }

    @GetMapping("/list")
    public Result<List<AiSession>> list() {
        return Result.ok(historyService.listSessions(SecurityUtils.currentUserId()));
    }

    @PostMapping("/create")
    public Result<AiSession> create(@RequestBody(required = false) CreateSessionReq req) {
        Long agentId = req == null ? null : req.getAgentId();
        String modelName = req == null ? null : req.getModelName();
        return Result.ok(historyService.createSession(SecurityUtils.currentUserId(), agentId, modelName));
    }

    @PutMapping("/{id}/title")
    public Result<AiSession> rename(@PathVariable Long id, @RequestBody RenameReq req) {
        return Result.ok(historyService.renameSession(SecurityUtils.currentUserId(), id, req.getTitle()));
    }

    @GetMapping("/{id}/messages")
    public Result<List<AiMessage>> messages(@PathVariable Long id) {
        return Result.ok(historyService.listMessages(SecurityUtils.currentUserId(), id));
    }

    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable Long id) {
        historyService.deleteSession(SecurityUtils.currentUserId(), id);
        return Result.ok();
    }

    @Data
    public static class CreateSessionReq {
        private Long agentId;
        private String modelName;
    }

    @Data
    public static class RenameReq {
        private String title;
    }
}
