package com.agent.platform.controller;

import com.agent.platform.common.Result;
import com.agent.platform.entity.AiToolLog;
import com.agent.platform.security.SecurityUtils;
import com.agent.platform.service.ToolLogService;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/logs")
public class LogController {

    private final ToolLogService toolLogService;

    public LogController(ToolLogService toolLogService) {
        this.toolLogService = toolLogService;
    }

    @GetMapping("/tools")
    public Result<Page<AiToolLog>> listTools(
            @RequestParam(value = "toolName", required = false) String toolName,
            @RequestParam(value = "toolSource", required = false) String toolSource,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "size", defaultValue = "20") int size) {
        return Result.ok(toolLogService.queryLogs(
                SecurityUtils.currentUserId(), toolName, toolSource, status, page, size));
    }

    @GetMapping("/stats")
    public Result<Map<String, Object>> stats() {
        return Result.ok(toolLogService.stats(SecurityUtils.currentUserId()));
    }
}
