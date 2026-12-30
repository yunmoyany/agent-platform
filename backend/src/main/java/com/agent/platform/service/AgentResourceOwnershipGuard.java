package com.agent.platform.service;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.entity.AiKnowledgeBase;
import com.agent.platform.entity.AiMcpServer;
import com.agent.platform.entity.AiModelProvider;
import com.agent.platform.mapper.KnowledgeBaseMapper;
import com.agent.platform.mapper.McpServerMapper;
import com.agent.platform.mapper.ModelProviderMapper;
import lombok.extern.slf4j.Slf4j;

import java.util.List;

/**
 * Save-side ownership guard for resources an Agent can bind: knowledge bases, model providers
 * and MCP servers.
 *
 * <p>Runtime retrieval re-scopes every one of these by the current {@code userId} as defense in
 * depth (see {@code KnowledgeBaseService.filterOwnedKbIds}, {@code McpClientService.buildToolCallbacks},
 * {@code ModelProviderService.resolveProvider}). This guard closes the save-side attack entry so one
 * user's private resource ids can never be persisted into another user's agent configuration.</p>
 *
 * <p>Shared-resource rules (matching the entities' own ownership model):</p>
 * <ul>
 *   <li><b>Knowledge bases</b> are per-user private (no public/builtin flag): only rows owned by the
 *       current user are bindable; a {@code null} owner is treated as not owned.</li>
 *   <li><b>Model providers</b>: a system/shared provider ({@code isSystem = 1}) is bindable by anyone;
 *       otherwise the row must be owned by the current user.</li>
 *   <li><b>MCP servers</b> are per-user private (no public/builtin flag): only rows owned by the
 *       current user are bindable; a {@code null} owner is treated as not owned.</li>
 * </ul>
 *
 * <p>An id that cannot be found in the DB is left to runtime filtering (warn only) rather than
 * rejected at bind time, so a stale/unknown id never blocks saving an agent.</p>
 */
@Slf4j
final class AgentResourceOwnershipGuard {

    private AgentResourceOwnershipGuard() {
    }

    /** Reject binding KB records that belong to another user. Unknown ids are passed through. */
    static void checkKbOwnership(Long userId, List<Long> kbIds, KnowledgeBaseMapper mapper) {
        if (kbIds == null || kbIds.isEmpty() || mapper == null) {
            return;
        }
        for (Long kbId : kbIds) {
            if (kbId == null) {
                continue;
            }
            AiKnowledgeBase kb = mapper.selectById(kbId);
            if (kb == null) {
                log.warn("Agent bind kbId={} not found, skipped ownership check (userId={})", kbId, userId);
                continue;
            }
            if (kb.getUserId() == null || !kb.getUserId().equals(userId)) {
                throw new BusinessException(ErrorCode.FORBIDDEN, "无权绑定他人私有知识库（kbId=" + kbId + "）");
            }
        }
    }

    /** Reject binding a non-system provider owned by another user. Unknown ids are passed through. */
    static void checkProviderOwnership(Long userId, Long providerId, ModelProviderMapper mapper) {
        if (providerId == null || mapper == null) {
            return;
        }
        AiModelProvider provider = mapper.selectById(providerId);
        if (provider == null) {
            log.warn("Agent bind providerId={} not found, skipped ownership check (userId={})", providerId, userId);
            return;
        }
        boolean system = Integer.valueOf(1).equals(provider.getIsSystem());
        boolean owned = provider.getUserId() != null && provider.getUserId().equals(userId);
        if (!system && !owned) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权绑定他人私有模型供应商（providerId=" + providerId + "）");
        }
    }

    /** Reject binding MCP servers that belong to another user. Unknown ids are passed through. */
    static void checkMcpOwnership(Long userId, List<Long> mcpServerIds, McpServerMapper mapper) {
        if (mcpServerIds == null || mcpServerIds.isEmpty() || mapper == null) {
            return;
        }
        for (Long serverId : mcpServerIds) {
            if (serverId == null) {
                continue;
            }
            AiMcpServer server = mapper.selectById(serverId);
            if (server == null) {
                log.warn("Agent bind mcpServerId={} not found, skipped ownership check (userId={})", serverId, userId);
                continue;
            }
            if (server.getUserId() == null || !server.getUserId().equals(userId)) {
                throw new BusinessException(ErrorCode.FORBIDDEN,
                        "无权绑定他人私有 MCP 服务器（mcpServerId=" + serverId + "）");
            }
        }
    }
}
