package com.agent.platform.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 健康检查(阶段 0:验证骨架跑通)
 */
@RestController
@RequestMapping("/api")
public class HealthController {

    /**
     * 健康检查接口:返回服务状态、应用名、服务器时间戳
     * 用途:部署后探活 / 排查前端是否能连上后端
     */
    @GetMapping("/health")
    public Map<String, Object> health() {
        return Map.of(
                "status", "ok",
                "app", "agent-platform",
                "time", System.currentTimeMillis()
        );
    }
}
