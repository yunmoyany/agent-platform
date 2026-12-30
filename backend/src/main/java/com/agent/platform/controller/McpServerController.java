package com.agent.platform.controller;

import com.agent.platform.common.McpHeaderGuard;
import com.agent.platform.common.Result;
import com.agent.platform.entity.AiMcpServer;
import com.agent.platform.mapper.McpServerMapper;
import com.agent.platform.security.SecurityUtils;
import com.agent.platform.service.McpClientService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/mcp")
public class McpServerController {

    private final McpClientService mcpClientService;
    private final McpServerMapper mcpServerMapper;
    private final ObjectMapper objectMapper;

    /** Backward-compatible wiring used by standalone MockMvc contract tests. */
    public McpServerController(McpClientService mcpClientService) {
        this(mcpClientService, null, null);
    }

    @Autowired
    public McpServerController(McpClientService mcpClientService,
                               McpServerMapper mcpServerMapper,
                               ObjectMapper objectMapper) {
        this.mcpClientService = mcpClientService;
        this.mcpServerMapper = mcpServerMapper;
        this.objectMapper = objectMapper;
    }

    @GetMapping
    public Result<List<McpClientService.McpServerVO>> list() {
        List<McpClientService.McpServerVO> vos = mcpClientService.listForUser(SecurityUtils.currentUserId());
        if (vos != null) {
            vos.forEach(vo -> vo.setHeaders(McpHeaderGuard.mask(vo.getHeaders())));
        }
        return Result.ok(vos);
    }

    @PostMapping
    public Result<McpClientService.McpServerVO> create(@Valid @RequestBody McpClientService.SaveMcpReq req) {
        McpClientService.McpServerVO vo = mcpClientService.create(SecurityUtils.currentUserId(), req);
        if (vo != null) {
            vo.setHeaders(McpHeaderGuard.mask(vo.getHeaders()));
        }
        return Result.ok(vo);
    }

    @PutMapping("/{id}")
    public Result<McpClientService.McpServerVO> update(@PathVariable Long id,
                                                       @Valid @RequestBody McpClientService.SaveMcpReq req) {
        preserveStoredHeadersIfMasked(req, id);
        McpClientService.McpServerVO vo = mcpClientService.update(SecurityUtils.currentUserId(), id, req);
        if (vo != null) {
            vo.setHeaders(McpHeaderGuard.mask(vo.getHeaders()));
        }
        return Result.ok(vo);
    }

    @PostMapping("/{id}/sync")
    public Result<McpClientService.McpServerVO> sync(@PathVariable Long id) {
        McpClientService.McpServerVO vo = mcpClientService.syncTools(SecurityUtils.currentUserId(), id);
        if (vo != null) {
            vo.setHeaders(McpHeaderGuard.mask(vo.getHeaders()));
        }
        return Result.ok(vo);
    }

    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable Long id) {
        mcpClientService.delete(SecurityUtils.currentUserId(), id);
        return Result.ok();
    }

    /**
     * Replaces any mask-submitted sensitive header with the stored original, so the service layer
     * never persists a {@link McpHeaderGuard#MASK} literal or wipes previously configured credentials.
     * Stored headers may be an encrypted envelope, so decryption goes through {@code mcpClientService}
     * rather than parsing the raw column value as plaintext JSON. Ownership is still enforced by
     * the service's {@code requireOwned}.
     */
    private void preserveStoredHeadersIfMasked(McpClientService.SaveMcpReq req, Long id) {
        if (mcpServerMapper == null || req == null || mcpClientService == null) {
            return;
        }
        AiMcpServer existing = mcpServerMapper.selectById(id);
        if (existing == null) {
            return;
        }
        Map<String, String> stored = mcpClientService.decryptHeadersForMerge(existing.getHeadersJson());
        req.setHeaders(McpHeaderGuard.mergeForUpdate(req.getHeaders(), stored));
    }
}
