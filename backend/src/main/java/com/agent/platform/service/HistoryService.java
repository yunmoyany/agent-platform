package com.agent.platform.service;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.entity.AiAgent;
import com.agent.platform.entity.AiMessage;
import com.agent.platform.entity.AiSession;
import com.agent.platform.mapper.AgentMapper;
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
import org.springframework.data.redis.core.ValueOperations;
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

    /** Approximate character budget kept in the sliding window (rough proxy for token budget). */
    private static final int HISTORY_CHAR_BUDGET = 16_000;
    /** Hard cap on a single persisted message injected into the prompt. */
    private static final int MAX_SINGLE_MESSAGE_CHARS = 2_000;

    private final SessionMapper sessionMapper;
    private final MessageMapper messageMapper;
    private final AgentMapper agentMapper;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    public HistoryService(SessionMapper sessionMapper,
                          MessageMapper messageMapper,
                          AgentMapper agentMapper,
                          StringRedisTemplate redisTemplate,
                          ObjectMapper objectMapper) {
        this.sessionMapper = sessionMapper;
        this.messageMapper = messageMapper;
        this.agentMapper = agentMapper;
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
    }

    public AiSession createSession(Long userId, Long agentId, String modelName) {
        if (agentId != null) {
            AiAgent agent = agentMapper.selectById(agentId);
            boolean allowed = agent != null
                    && (userId.equals(agent.getUserId()) || Integer.valueOf(1).equals(agent.getIsBuiltin()));
            if (!allowed) {
                throw new BusinessException(ErrorCode.FORBIDDEN, "无权关联该智能体创建会话");
            }
        }
        AiSession session = new AiSession();
        session.setUserId(userId);
        session.setAgentId(agentId);
        session.setTitle("新对话");
        session.setModelName((modelName == null || modelName.isBlank()) ? "auto" : modelName);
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
        if (s == null || !userId.equals(s.getUserId())) {
            return null;
        }
        return s;
    }

    public AiSession renameSession(Long userId, Long sessionId, String title) {
        AiSession s = requireOwnedSession(userId, sessionId);
        String trimmed = title == null ? "" : title.trim();
        s.setTitle(safeTruncate(trimmed, MAX_RENAME_TITLE_CODE_POINTS, null));
        // Drop the stale counter snapshot so a concurrent turn's atomic increment is not overwritten.
        s.setMessageCount(null);
        sessionMapper.updateById(s);
        return s;
    }

    @Transactional(rollbackFor = Exception.class)
    public void deleteSession(Long userId, Long sessionId) {
        AiSession s = requireOwnedSession(userId, sessionId);
        messageMapper.delete(Wrappers.<AiMessage>lambdaQuery().eq(AiMessage::getSessionId, s.getId()));
        sessionMapper.deleteById(s.getId());
        bumpEpoch(s.getId());
        evictCache(s.getId());
    }

    /** Upper bound on messages returned by the history REST endpoint (newest 500, ascending order). */
    private static final int LIST_MESSAGES_LIMIT = 500;
    /** `ai_session.title` is VARCHAR(120) utf8mb4; keep manual rename well under the column width. */
    private static final int MAX_RENAME_TITLE_CODE_POINTS = 100;
    /** Auto-derived conversation title is capped at 24 code points plus an ellipsis. */
    private static final int MAX_AUTO_TITLE_CODE_POINTS = 24;

    public List<AiMessage> listMessages(Long userId, Long sessionId) {
        AiSession s = requireOwnedSession(userId, sessionId);
        // Newest N first, then reverse to chronological ascending order for the frontend.
        List<AiMessage> rows = messageMapper.selectList(
                Wrappers.<AiMessage>lambdaQuery()
                        .eq(AiMessage::getSessionId, s.getId())
                        .orderByDesc(AiMessage::getId)
                        .last("LIMIT " + LIST_MESSAGES_LIMIT));
        Collections.reverse(rows);
        return rows;
    }

    @Transactional(rollbackFor = Exception.class)
    public AiMessage appendUserMessage(Long userId, Long sessionId, String content, Long agentId, String modelName) {
        AiSession session = requireOwnedSession(userId, sessionId);
        if ((session.getMessageCount() == null || session.getMessageCount() == 0) && content != null) {
            String clean = content.replaceAll("\\s+", " ").trim();
            session.setTitle(safeTruncate(clean, MAX_AUTO_TITLE_CODE_POINTS, "…"));
        }
        if (agentId != null) session.setAgentId(agentId);
        if (modelName != null && !modelName.isBlank()) session.setModelName(modelName);

        AiMessage msg = new AiMessage();
        msg.setSessionId(sessionId);
        msg.setUserId(userId);
        msg.setRole("user");
        msg.setContent(content);
        messageMapper.insert(msg);

        // Persist title/agent/model first, then atomically bump the counter (no read-modify-write lost update).
        // The session row was read up front; its message_count snapshot is stale by now. Drop it from the
        // UPDATE so the atomic SQL increment below is never clobbered by this row-level write-back (the
        // NOT_NULL field strategy omits the null column from the generated UPDATE).
        session.setMessageCount(null);
        sessionMapper.updateById(session);
        sessionMapper.incrementMessageCount(sessionId);
        bumpEpoch(sessionId);
        evictCache(sessionId);
        return msg;
    }

    /**
     * Returns the caller's own message row (userId matches) or null. Used by PREFIX_CONTINUE to
     * reconstruct the interrupted user turn without trusting a raw messageId from the client.
     */
    public AiMessage findOwnedMessage(Long userId, Long messageId) {
        if (userId == null || messageId == null) {
            return null;
        }
        AiMessage m = messageMapper.selectById(messageId);
        if (m == null || !userId.equals(m.getUserId())) {
            return null;
        }
        return m;
    }

    /**
     * Completes an already-persisted partial assistant message in place (PREFIX_CONTINUE): the
     * disconnected turn was persisted by the grace expiry path, so the continuation must replace
     * that row's content instead of appending a duplicate assistant message. Cache/epoch bookkeeping
     * mirrors {@link #appendAssistantMessage} (minus the message-count increment, which already
     * happened when the partial row was written).
     */
    @Transactional(rollbackFor = Exception.class)
    public AiMessage replaceAssistantMessage(Long userId, Long messageId, String content,
                                             String toolCallsJson, String citationsJson,
                                             Integer promptTokens, Integer completionTokens, Long latencyMs) {
        AiMessage m = messageMapper.selectById(messageId);
        if (m == null || !userId.equals(m.getUserId()) || !"assistant".equals(m.getRole())) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "消息不存在或无权访问");
        }
        if (content != null) m.setContent(content);
        if (toolCallsJson != null) m.setToolCallsJson(toolCallsJson);
        if (citationsJson != null) m.setCitationsJson(citationsJson);
        if (promptTokens != null) m.setPromptTokens(promptTokens);
        if (completionTokens != null) m.setCompletionTokens(completionTokens);
        if (latencyMs != null) m.setLatencyMs(latencyMs);
        messageMapper.updateById(m);
        bumpEpoch(m.getSessionId());
        evictCache(m.getSessionId());
        return m;
    }

    @Transactional(rollbackFor = Exception.class)
    public AiMessage appendAssistantMessage(Long userId, Long sessionId, String content,
                                            String toolCallsJson, String citationsJson,
                                            int promptTokens, int completionTokens, long latencyMs) {
        AiSession session = sessionMapper.selectById(sessionId);
        if (session == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "会话不存在，无法写入 assistant 消息");
        }
        if (!userId.equals(session.getUserId())) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权向该会话写入消息");
        }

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

        sessionMapper.incrementMessageCount(sessionId);
        bumpEpoch(sessionId);
        evictCache(sessionId);
        return msg;
    }

    /**
     * Loads the previous `limit` messages strictly BEFORE `excludeMessageId` (if provided) so the
     * current user message is NEVER duplicated in the prompt sent to the LLM.
     *
     * The Redis cache stores recent messages by id; exclusion by `< excludeMessageId` and the
     * character budget are applied on read, so the cached window stays safe across turns.
     */
    public List<Message> buildHistory(Long sessionId, int limit, Long excludeMessageId) {
        int safeLimit = Math.max(0, Math.min(60, limit));
        if (safeLimit == 0) return List.of();

        List<Map<String, String>> cached = readCache(sessionId, safeLimit);
        List<Map<String, String>> compact;
        if (cached != null) {
            compact = filterExcluded(cached, excludeMessageId);
        } else {
            var query = Wrappers.<AiMessage>lambdaQuery()
                    .eq(AiMessage::getSessionId, sessionId)
                    .in(AiMessage::getRole, List.of("user", "assistant"))
                    .orderByDesc(AiMessage::getId)
                    .last("LIMIT " + safeLimit);
            if (excludeMessageId != null) {
                query.lt(AiMessage::getId, excludeMessageId);
            }

            // Cache-aside race guard: snapshot the cache generation before touching the DB. If another
            // writer inserts/evicts while this reader is preempted, the generation changes and the stale
            // snapshot must NOT be pushed back into the cache (otherwise it would shadow the new messages
            // for the rest of the 30-minute TTL).
            long epochBefore = currentEpoch(sessionId);
            List<AiMessage> rows = messageMapper.selectList(query);
            Collections.reverse(rows);

            compact = new ArrayList<>(rows.size());
            for (AiMessage r : rows) {
                Map<String, String> pair = new LinkedHashMap<>();
                pair.put("id", String.valueOf(r.getId()));
                pair.put("role", r.getRole());
                pair.put("content", r.getContent() == null ? "" : r.getContent());
                compact.add(pair);
            }
            if (excludeMessageId == null) {
                // Only complete, un-excluded windows may be cached under the shared `limit` field; and only
                // when no concurrent writer invalidated the snapshot while we were reading the DB.
                if (currentEpoch(sessionId) == epochBefore) {
                    writeCache(sessionId, safeLimit, compact);
                }
            }
        }

        compact = applyBudget(compact, safeLimit);
        return toSpringMessages(compact);
    }

    private List<Map<String, String>> filterExcluded(List<Map<String, String>> entries, Long excludeId) {
        if (excludeId == null) {
            return new ArrayList<>(entries);
        }
        List<Map<String, String>> out = new ArrayList<>();
        for (Map<String, String> e : entries) {
            String idStr = e.get("id");
            if (idStr == null) {
                out.add(e);
                continue;
            }
            Long id = Long.valueOf(idStr);
            if (id < excludeId) {
                out.add(e);
            }
        }
        return out;
    }

    /**
     * Truncates over-long single messages and drops oldest messages until the total stays under the
     * character budget, always retaining the most recent turn.
     */
    private List<Map<String, String>> applyBudget(List<Map<String, String>> entries, int safeLimit) {
        List<Map<String, String>> list = new ArrayList<>(entries.size());
        long total = 0;
        for (Map<String, String> e : entries) {
            String content = e.get("content");
            if (content == null) content = "";
            if (content.length() > MAX_SINGLE_MESSAGE_CHARS) {
                content = content.substring(0, MAX_SINGLE_MESSAGE_CHARS) + "…";
                e.put("content", content);
            }
            total += content.length();
            list.add(e);
        }
        while (total > HISTORY_CHAR_BUDGET && list.size() > 1) {
            String dropped = list.remove(0).get("content");
            total -= dropped == null ? 0 : dropped.length();
        }
        if (list.size() > safeLimit) {
            list = new ArrayList<>(list.subList(list.size() - safeLimit, list.size()));
        }
        return list;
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

    /**
     * Code-point-safe truncation so an emoji / surrogate pair is never split into an illegal half.
     */
    private static String safeTruncate(String text, int maxCodePoints, String ellipsis) {
        if (text == null) return "";
        int ellipsisPoints = ellipsis == null ? 0 : ellipsis.codePointCount(0, ellipsis.length());
        int budget = Math.max(0, maxCodePoints - ellipsisPoints);
        int count = text.codePointCount(0, text.length());
        if (count <= maxCodePoints) return text;
        int end = text.offsetByCodePoints(0, budget);
        return text.substring(0, end) + (ellipsis == null ? "" : ellipsis);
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
            Object raw = redisTemplate.opsForHash().get(CACHE_PREFIX + sessionId, String.valueOf(limit));
            if (raw instanceof String s && !s.isBlank()) {
                return objectMapper.readValue(s, new TypeReference<>() {});
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private void writeCache(Long sessionId, int limit, List<Map<String, String>> pairs) {
        try {
            String key = CACHE_PREFIX + sessionId;
            redisTemplate.opsForHash().put(key, String.valueOf(limit), objectMapper.writeValueAsString(pairs));
            redisTemplate.expire(key, Duration.ofMinutes(30));
        } catch (Exception ignored) {
        }
    }

    private void evictCache(Long sessionId) {
        try {
            redisTemplate.delete(CACHE_PREFIX + sessionId);
        } catch (Exception ignored) {
        }
    }

    /**
     * Cache generation (epoch) per session: bumped on every write/delete so a reader that missed the
     * cache, queried the DB, and got preempted can detect a concurrent invalidation and skip pushing its
     * stale snapshot back. Absent Redis / mocked mocks degrade to epoch 0, keeping existing behaviour.
     */
    private String epochKey(Long sessionId) {
        return CACHE_PREFIX + sessionId + ":epoch";
    }

    private long currentEpoch(Long sessionId) {
        try {
            ValueOperations<String, String> ops = redisTemplate == null ? null : redisTemplate.opsForValue();
            if (ops == null) return 0L;
            String raw = ops.get(epochKey(sessionId));
            if (raw == null || raw.isBlank()) return 0L;
            return Long.parseLong(raw.trim());
        } catch (Exception ignored) {
            return 0L;
        }
    }

    private void bumpEpoch(Long sessionId) {
        try {
            ValueOperations<String, String> ops = redisTemplate == null ? null : redisTemplate.opsForValue();
            if (ops == null) return;
            Long next = ops.increment(epochKey(sessionId));
            if (next == null) {
                ops.set(epochKey(sessionId), "1");
            }
        } catch (Exception ignored) {
        }
    }
}
