package com.agent.platform.controller;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.common.Result;
import com.agent.platform.security.SecurityUtils;
import com.agent.platform.service.sandbox.SandboxExecutionService;
import com.agent.platform.service.sandbox.SandboxRunResult;
import com.agent.platform.service.sandbox.SandboxStatusView;
import lombok.Data;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Authenticated Docker code sandbox endpoints. Both endpoints are under SecurityConfig's
 * {@code anyRequest().authenticated()} and also explicitly resolve {@link SecurityUtils#currentUserId()}.
 */
@RestController
@RequestMapping("/api/sandbox")
public class SandboxController {

    private final SandboxExecutionService sandboxService;

    public SandboxController(SandboxExecutionService sandboxService) {
        this.sandboxService = sandboxService;
    }

    @GetMapping("/status")
    public Result<SandboxStatusView> status() {
        SecurityUtils.currentUserId();
        return Result.ok(sandboxService.statusInfo());
    }

    @PostMapping("/run")
    public Result<SandboxRunResult> run(@RequestBody(required = false) RunRequest req) {
        Long userId = SecurityUtils.currentUserId();
        if (req == null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "请求体不能为空");
        }
        return Result.ok(sandboxService.runCode(userId, req.getLanguage(), req.getCode(), req.getTimeoutSeconds()));
    }

    @Data
    public static class RunRequest {
        private String language;
        private String code;
        private Integer timeoutSeconds;
    }
}
