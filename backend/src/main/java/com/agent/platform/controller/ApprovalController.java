package com.agent.platform.controller;

import com.agent.platform.common.Result;
import com.agent.platform.entity.AiApprovalRequest;
import com.agent.platform.security.SecurityUtils;
import com.agent.platform.service.HitlApprovalService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Data;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/approvals")
public class ApprovalController {

    private final HitlApprovalService approvalService;

    public ApprovalController(HitlApprovalService approvalService) {
        this.approvalService = approvalService;
    }

    @GetMapping
    public Result<List<AiApprovalRequest>> list() {
        return Result.ok(approvalService.listRecent(SecurityUtils.currentUserId()));
    }

    @PostMapping("/{id}/decision")
    public Result<AiApprovalRequest> decide(@PathVariable String id, @Valid @RequestBody DecisionReq req) {
        return Result.ok(approvalService.decide(
                SecurityUtils.currentUserId(), id, Boolean.TRUE.equals(req.getApproved()), req.getNote()));
    }

    @Data
    public static class DecisionReq {
        @NotNull(message = "请明确指定审批结论 approved (true/false)")
        private Boolean approved;
        @Size(max = 300, message = "审批备注最长 300 字符")
        private String note;
    }
}
