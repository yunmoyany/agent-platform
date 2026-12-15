package com.agent.platform.controller;

import com.agent.platform.common.Result;
import com.agent.platform.security.SecurityUtils;
import com.agent.platform.service.McpClientService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/mcp")
public class McpServerController {

    private final McpClientService mcpClientService;

    public McpServerController(McpClientService mcpClientService) {
        this.mcpClientService = mcpClientService;
    }

    @GetMapping
    public Result<List<McpClientService.McpServerVO>> list() {
        return Result.ok(mcpClientService.listForUser(SecurityUtils.currentUserId()));
    }

    @PostMapping
    public Result<McpClientService.McpServerVO> create(@Valid @RequestBody McpClientService.SaveMcpReq req) {
        return Result.ok(mcpClientService.create(SecurityUtils.currentUserId(), req));
    }

    @PutMapping("/{id}")
    public Result<McpClientService.McpServerVO> update(@PathVariable Long id,
                                                       @Valid @RequestBody McpClientService.SaveMcpReq req) {
        return Result.ok(mcpClientService.update(SecurityUtils.currentUserId(), id, req));
    }

    @PostMapping("/{id}/sync")
    public Result<McpClientService.McpServerVO> sync(@PathVariable Long id) {
        return Result.ok(mcpClientService.syncTools(SecurityUtils.currentUserId(), id));
    }

    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable Long id) {
        mcpClientService.delete(SecurityUtils.currentUserId(), id);
        return Result.ok();
    }
}
