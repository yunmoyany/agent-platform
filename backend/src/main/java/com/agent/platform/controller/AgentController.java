package com.agent.platform.controller;

import com.agent.platform.common.Result;
import com.agent.platform.security.SecurityUtils;
import com.agent.platform.service.AgentService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/agents")
public class AgentController {

    private final AgentService agentService;

    public AgentController(AgentService agentService) {
        this.agentService = agentService;
    }

    @GetMapping
    public Result<List<AgentService.AgentVO>> list() {
        return Result.ok(agentService.listForUser(SecurityUtils.currentUserId()));
    }

    @PostMapping
    public Result<AgentService.AgentVO> create(@Valid @RequestBody AgentService.SaveAgentReq req) {
        return Result.ok(agentService.create(SecurityUtils.currentUserId(), req));
    }

    @PutMapping("/{id}")
    public Result<AgentService.AgentVO> update(@PathVariable Long id,
                                               @Valid @RequestBody AgentService.SaveAgentReq req) {
        return Result.ok(agentService.update(SecurityUtils.currentUserId(), id, req));
    }

    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable Long id) {
        agentService.delete(SecurityUtils.currentUserId(), id);
        return Result.ok();
    }
}
