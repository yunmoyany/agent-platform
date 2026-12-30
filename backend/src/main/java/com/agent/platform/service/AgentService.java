package com.agent.platform.service;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.entity.AiAgent;
import com.agent.platform.entity.AiKnowledgeBase;
import com.agent.platform.entity.AiModelProvider;
import com.agent.platform.mapper.AgentMapper;
import com.agent.platform.mapper.KnowledgeBaseMapper;
import com.agent.platform.mapper.ModelProviderMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;

@Slf4j
@Service
public class AgentService {

    private final AgentMapper agentMapper;
    private final KnowledgeBaseMapper knowledgeBaseMapper;
    private final ModelProviderMapper modelProviderMapper;
    private final ObjectMapper objectMapper;

    public AgentService(AgentMapper agentMapper,
                        KnowledgeBaseMapper knowledgeBaseMapper,
                        ModelProviderMapper modelProviderMapper,
                        ObjectMapper objectMapper) {
        this.agentMapper = agentMapper;
        this.knowledgeBaseMapper = knowledgeBaseMapper;
        this.modelProviderMapper = modelProviderMapper;
        this.objectMapper = objectMapper;
    }

    public List<AgentVO> listForUser(Long userId) {
        List<AiAgent> rows = agentMapper.selectList(
                Wrappers.<AiAgent>lambdaQuery()
                        .and(w -> w.eq(AiAgent::getUserId, userId).or().eq(AiAgent::getIsBuiltin, 1))
                        .orderByDesc(AiAgent::getIsBuiltin)
                        .orderByDesc(AiAgent::getId));
        return rows.stream().map(this::toVO).toList();
    }

    public AiAgent resolveForChat(Long userId, Long agentId) {
        if (agentId != null) {
            AiAgent found = agentMapper.selectById(agentId);
            if (found != null && (found.getUserId().equals(userId) || Integer.valueOf(1).equals(found.getIsBuiltin()))) {
                return found;
            }
        }
        List<AiAgent> list = agentMapper.selectList(
                Wrappers.<AiAgent>lambdaQuery()
                        .and(w -> w.eq(AiAgent::getUserId, userId).or().eq(AiAgent::getIsBuiltin, 1))
                        .orderByDesc(AiAgent::getIsBuiltin)
                        .orderByAsc(AiAgent::getId)
                        .last("LIMIT 1"));
        if (!list.isEmpty()) {
            return list.get(0);
        }
        // Fallback default in-memory agent
        AiAgent fallback = new AiAgent();
        fallback.setName("全能智能助手");
        fallback.setSystemPrompt("你是一个专业、严谨、乐于助人的 AI 智能体，能够合理利用工具与知识库回答问题。");
        fallback.setModelName("glm-4-flash");
        fallback.setTemperature(0.7);
        fallback.setMaxHistory(20);
        fallback.setEnabledToolsJson("[\"getCurrentTime\",\"calculate\",\"queryCityInfo\",\"getWeather\"]");
        fallback.setRagTopK(5);
        fallback.setRagThreshold(0.35);
        return fallback;
    }

    public AgentVO create(Long userId, SaveAgentReq req) {
        AiAgent agent = new AiAgent();
        agent.setUserId(userId);
        agent.setIsBuiltin(0);
        applyFields(userId, agent, req);
        agentMapper.insert(agent);
        return toVO(agent);
    }

    public AgentVO update(Long userId, Long id, SaveAgentReq req) {
        AiAgent existing = agentMapper.selectById(id);
        if (existing == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "智能体不存在");
        }
        if (!existing.getUserId().equals(userId)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权修改该智能体");
        }
        applyFields(userId, existing, req);
        agentMapper.updateById(existing);
        return toVO(existing);
    }

    public void delete(Long userId, Long id) {
        AiAgent existing = agentMapper.selectById(id);
        if (existing == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "智能体不存在");
        }
        if (Integer.valueOf(1).equals(existing.getIsBuiltin()) || !existing.getUserId().equals(userId)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "系统内置或他人智能体不可删除");
        }
        agentMapper.deleteById(id);
    }

    public List<String> parseStringList(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    public List<Long> parseLongList(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private void applyFields(Long userId, AiAgent a, SaveAgentReq req) {
        validateKbOwnership(userId, req.getKbIds());
        validateProviderOwnership(userId, req.getProviderId());
        a.setName(req.getName().trim());
        a.setAvatar((req.getAvatar() == null || req.getAvatar().isBlank()) ? "Bot" : req.getAvatar().trim());
        a.setDescription(req.getDescription() == null ? "" : req.getDescription().trim());
        a.setSystemPrompt(req.getSystemPrompt() == null || req.getSystemPrompt().isBlank()
                ? "你是一个专业、可靠的 AI 智能体助手。" : req.getSystemPrompt().trim());
        a.setProviderId(req.getProviderId());
        a.setModelName(req.getModelName() == null ? "" : req.getModelName().trim());
        a.setTemperature(req.getTemperature() == null ? 0.7 : Math.max(0.0, Math.min(2.0, req.getTemperature())));
        a.setMaxHistory(req.getMaxHistory() == null ? 20 : Math.max(2, Math.min(60, req.getMaxHistory())));
        a.setRagTopK(req.getRagTopK() == null ? 5 : Math.max(1, Math.min(15, req.getRagTopK())));
        a.setRagThreshold(req.getRagThreshold() == null ? 0.35 : Math.max(0.0, Math.min(1.0, req.getRagThreshold())));
        a.setEnabledToolsJson(writeJson(req.getEnabledTools()));
        a.setApprovalToolsJson(writeJson(req.getApprovalTools()));
        a.setMcpServerIdsJson(writeJson(req.getMcpServerIds()));
        a.setKbIdsJson(writeJson(req.getKbIds()));
    }

    /**
     * Reject binding KB records that clearly belong to another user. KB rows are private (no system flag);
     * a record not found in DB is left to runtime filtering (warn only) so we never block on a stale/unknown id.
     */
    private void validateKbOwnership(Long userId, List<Long> kbIds) {
        if (kbIds == null || kbIds.isEmpty()) {
            return;
        }
        for (Long kbId : kbIds) {
            if (kbId == null) continue;
            AiKnowledgeBase kb = knowledgeBaseMapper.selectById(kbId);
            if (kb == null) {
                log.warn("Agent bind kbId={} not found, skipped ownership check (userId={})", kbId, userId);
                continue;
            }
            if (kb.getUserId() == null || !kb.getUserId().equals(userId)) {
                throw new BusinessException(ErrorCode.FORBIDDEN, "无权绑定他人私有知识库（kbId=" + kbId + "）");
            }
        }
    }

    /**
     * Reject binding a non-system provider owned by another user. Unknown / null providerId is left to
     * runtime resolution (which falls back to an owned or system provider).
     */
    private void validateProviderOwnership(Long userId, Long providerId) {
        if (providerId == null) {
            return;
        }
        AiModelProvider provider = modelProviderMapper.selectById(providerId);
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

    private String writeJson(Object list) {
        try {
            return objectMapper.writeValueAsString(list == null ? List.of() : list);
        } catch (Exception e) {
            return "[]";
        }
    }

    public AgentVO toVO(AiAgent a) {
        AgentVO vo = new AgentVO();
        vo.setId(a.getId());
        vo.setName(a.getName());
        vo.setAvatar(a.getAvatar());
        vo.setDescription(a.getDescription());
        vo.setSystemPrompt(a.getSystemPrompt());
        vo.setProviderId(a.getProviderId());
        vo.setModelName(a.getModelName());
        vo.setTemperature(a.getTemperature());
        vo.setMaxHistory(a.getMaxHistory());
        vo.setEnabledTools(parseStringList(a.getEnabledToolsJson()));
        vo.setApprovalTools(parseStringList(a.getApprovalToolsJson()));
        vo.setMcpServerIds(parseLongList(a.getMcpServerIdsJson()));
        vo.setKbIds(parseLongList(a.getKbIdsJson()));
        vo.setRagTopK(a.getRagTopK());
        vo.setRagThreshold(a.getRagThreshold());
        vo.setBuiltin(Integer.valueOf(1).equals(a.getIsBuiltin()));
        return vo;
    }

    @Data
    public static class SaveAgentReq {
        @NotBlank(message = "智能体名称不能为空")
        @Size(max = 100, message = "智能体名称最长 100 字符")
        private String name;
        private String avatar;
        @Size(max = 300, message = "描述最长 300 字符")
        private String description;
        private String systemPrompt;
        private Long providerId;
        private String modelName;
        private Double temperature;
        private Integer maxHistory;
        private List<String> enabledTools;
        private List<String> approvalTools;
        private List<Long> mcpServerIds;
        private List<Long> kbIds;
        private Integer ragTopK;
        private Double ragThreshold;
    }

    @Data
    public static class AgentVO {
        private Long id;
        private String name;
        private String avatar;
        private String description;
        private String systemPrompt;
        private Long providerId;
        private String modelName;
        private Double temperature;
        private Integer maxHistory;
        private List<String> enabledTools;
        private List<String> approvalTools;
        private List<Long> mcpServerIds;
        private List<Long> kbIds;
        private Integer ragTopK;
        private Double ragThreshold;
        private boolean builtin;
    }
}
