package com.agent.platform.service;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.entity.AiMessage;
import com.agent.platform.entity.AiSession;
import com.agent.platform.mapper.MessageMapper;
import com.agent.platform.mapper.SessionMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.*;

/**
 * Multi-tenant Session & Conversation Memory Service with Redis hot-context caching.
 * Fixes the v1 bug where the current user message was saved before history query and sent twice to the LLM.
 */
@Slf4j
@Service
public class HistoryService {

    private static final String CACHE_PREFIX = "agent:ctx:session:";

    private final SessionMapper sessionMapper;
    private final MessageMapper messageMapper;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    public HistoryService(SessionMapper sessionMapper,
                          MessageMapper messageMapper,
                          StringRedisTemplate redisTemplate,
                          ObjectMapper objectMapper) {
        this.sessionMapper = sessionMapper;
        this.messageMapper = messageMapper;
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
    }

    public AiSession createSession(Long userId, Long agentId, String modelName) {
        AiSession session = new AiSession();
        session.setUserId(userId);
        session.setAgentId(agentId);
        session.setTitle("新对话");
        session.setModelName((modelName == null || modelName.isBlank()) ? "glm-4-flash" : modelName);
        session.setMessageCount(0);
        sessionMapper.insert(session);
        return session;
    }

    public List<AiSession> listSessions(Long userId) {
        return sessionMapper.selectList(
                Wrappers.<AiSession>lambdaQuery()
                        .eq(AiSession::getUserId, userId)
                        .orderByDesc(AiSession::getUpdatedTime)
                        .orderByDesc(AiSession::getId));
    }

    public AiSession getOwnedSession(Long userId, Long sessionId) {
        if (sessionId == null) return null;
        AiSession s = sessionMapper.selectById(sessionId);
        if (s == null || !s.getUserId().equals(userId)) {
            return null;
        }
        return s;
    }

    public AiSession renameSession(Long userId, Long sessionId, String title) {
        AiSession s = requireOwnedSession(userId, sessionId);
        s.setTitle(title.trim().length() > 100 ? title.trim().substring(0, 100) : title.trim());
        sessionMapper.updateById(s);
        return s;
    }

    @Transactional(rollbackFor = Exception.class)
    public void deleteSession(Long userId, Long sessionId) {
        AiSession s = requireOwnedSession(userId, sessionId);
        messageMapper.delete(Wrappers.<AiMessage>lambdaQuery().eq(AiMessage::getSessionId, s.getId()));
        sessionMapper.deleteById(s.getId());
        evictCache(s.getId());
    }

    public List<AiMessage> listMessages(Long userId, Long sessionId) {
        AiSession s = requireOwnedSession(userId, sessionId);
        return messageMapper.selectList(
                Wrappers.<AiMessage>lambdaQuery()
                        .eq(AiMessage::getSessionId, s.getId())
                        .orderByAsc(AiMessage::getId));
    }

    @Transactional(rollbackFor = Exception.class)
    public AiMessage appendUserMessage(Long userId, Long sessionId, String content, Long agentId, String modelName) {
        AiSession session = requireOwnedSession(userId, sessionId);
        if ((session.getMessageCount() == null || session.getMessageCount() == 0) && content != null) {
            String clean = content.replaceAll("\\s+", " ").trim();
            session.setTitle(clean.length() > 24 ? clean.substring(0, 24) + "…" : clean);
        }
        if (agentId != null) session.setAgentId(agentId);
        if (modelName != null && !modelName.isBlank()) session.setModelName(modelName);

        AiMessage msg = new AiMessage();
        msg.setSessionId(sessionId);
        msg.setUserId(userId);
        msg.setRole("user");
        msg.setContent(content);
        messageMapper.insert(msg);

        session.setMessageCount((session.getMessageCount() == null ? 0 : session.getMessageCount()) + 1);
        sessionMapper.updateById(session);
        evictCache(sessionId);
        return msg;
    }

    @Transactional(rollbackFor = Exception.class)
    public AiMessage appendAssistantMessage(Long userId, Long sessionId, String content,
                                            String toolCallsJson, String citationsJson,
                                            int promptTokens, int completionTokens, long latencyMs) {
        AiSession session = sessionMapper.selectById(sessionId);
        if (session == null) return null;

        AiMessage msg = new AiMessage();
        msg.setSessionId(sessionId);
        msg.setUserId(userId);
        msg.setRole("assistant");
        msg.setContent(content == null ? "" : content);
        msg.setToolCallsJson(toolCallsJson);
        msg.setCitationsJson(citationsJson);
        msg.setPromptTokens(promptTokens);
        msg.setCompletionTokens(completionTokens);
        msg.setLatencyMs(latencyMs);
        messageMapper.insert(msg);

        session.setMessageCount((session.getMessageCount() == null ? 0 : session.getMessageCount()) + 1);
        sessionMapper.updateById(session);
        evictCache(sessionId);
        return msg;
    }

    /**
     * Loads the previous `limit` messages strictly BEFORE `excludeMessageId` (if provided) so the
     * current user message is NEVER duplicated in the prompt sent to the LLM.
     */
    public List<Message> buildHistory(Long sessionId, int limit, Long excludeMessageId) {
        int safeLimit = Math.max(0, Math.min(60, limit));
        if (safeLimit == 0) return List.of();

        List<Map<String, String>> cached = (excludeMessageId == null) ? readCache(sessionId, safeLimit) : null;
        if (cached != null) {
            return toSpringMessages(cached);
        }

        var query = Wrappers.<AiMessage>lambdaQuery()
                .eq(AiMessage::getSessionId, sessionId)
                .in(AiMessage::getRole, List.of("user", "assistant"))
                .orderByDesc(AiMessage::getId)
                .last("LIMIT " + safeLimit);
        if (excludeMessageId != null) {
            query.lt(AiMessage::getId, excludeMessageId);
        }

        List<AiMessage> rows = messageMapper.selectList(query);
        Collections.reverse(rows);

        List<Map<String, String>> compact = rows.stream()
                .map(r -> Map.of("role", r.getRole(), "content", r.getContent() == null ? "" : r.getContent()))
                .toList();
        if (excludeMessageId == null) {
            writeCache(sessionId, safeLimit, compact);
        }
        return toSpringMessages(compact);
    }

    private List<Message> toSpringMessages(List<Map<String, String>> pairs) {
        List<Message> result = new ArrayList<>(pairs.size());
        for (Map<String, String> p : pairs) {
            if ("user".equals(p.get("role"))) {
                result.add(new UserMessage(p.get("content")));
            } else if ("assistant".equals(p.get("role"))) {
                result.add(new AssistantMessage(p.get("content")));
            }
        }
        return result;
    }

    private AiSession requireOwnedSession(Long userId, Long sessionId) {
        AiSession s = getOwnedSession(userId, sessionId);
        if (s == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "会话不存在或无权访问");
        }
        return s;
    }

    private List<Map<String, String>> readCache(Long sessionId, int limit) {
        try {
            String raw = redisTemplate.opsForValue().get(CACHE_PREFIX + sessionId + ":" + limit);
            if (raw != null && !raw.isBlank()) {
                return objectMapper.readValue(raw, new TypeReference<>() {});
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private void writeCache(Long sessionId, int limit, List<Map<String, String>> pairs) {
        try {
            redisTemplate.opsForValue().set(
                    CACHE_PREFIX + sessionId + ":" + limit,
                    objectMapper.writeValueAsString(pairs),
                    Duration.ofMinutes(30));
        } catch (Exception ignored) {
        }
    }

    private void evictCache(Long sessionId) {
        try {
            Set<String> keys = redisTemplate.keys(CACHE_PREFIX + sessionId + ":*");
            if (keys != null && !keys.isEmpty()) {
                redisTemplate.delete(keys);
            }
        } catch (Exception ignored) {
        }
    }
}
