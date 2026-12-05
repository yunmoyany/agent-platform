package com.agent.platform.service;

import com.agent.platform.entity.AiMessage;
import com.agent.platform.entity.AiSession;
import com.agent.platform.mapper.MessageMapper;
import com.agent.platform.mapper.SessionMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 会话记忆服务(阶段 3 核心)
 *
 * 职责:
 *  1. 会话管理:创建 / 列表 / 删除 / 标题自动生成
 *  2. 消息持久化:每条 user/assistant 消息落库,重启不丢
 *  3. 上下文组装:把最近 N 条历史转成 Spring AI 的 Message 列表,
 *     拼进下一轮对话的 prompt —— 这就是"记忆"能生效的机制
 */
@Slf4j
@Service
public class HistoryService {

    /** 组装上下文时携带的最近消息条数(超过模型窗口会稀释注意力,取 20 条足够) */
    private static final int HISTORY_SIZE = 20;

    private final SessionMapper sessionMapper;
    private final MessageMapper messageMapper;

    /** 构造器注入:会话 Mapper + 消息 Mapper */
    public HistoryService(SessionMapper sessionMapper, MessageMapper messageMapper) {
        this.sessionMapper = sessionMapper;
        this.messageMapper = messageMapper;
    }

    // ==================== 会话管理 ====================

    /** 新建一个会话(标题等首条消息再自动生成) */
    public AiSession createSession() {
        AiSession session = new AiSession();
        session.setTitle("新对话");
        session.setModel("glm-4-flash");
        session.setMessageCount(0);
        sessionMapper.insert(session);
        log.info("创建会话: id={}", session.getId());
        return session;
    }

    /** 会话列表(按更新时间倒序,最近聊的排前面) */
    public List<AiSession> listSessions() {
        return sessionMapper.selectList(
                Wrappers.<AiSession>lambdaQuery().orderByDesc(AiSession::getUpdatedTime));
    }

    /** 按 ID 查询会话,不存在返回 null(ChatService 用它判断是否需要自动新建会话) */
    public AiSession getSession(Long sessionId) {
        return sessionMapper.selectById(sessionId);
    }

    /** 删除会话及其全部消息(级联) */
    public void deleteSession(Long sessionId) {
        messageMapper.delete(Wrappers.<AiMessage>lambdaQuery().eq(AiMessage::getSessionId, sessionId));
        sessionMapper.deleteById(sessionId);
        log.info("删除会话: id={}", sessionId);
    }

    // ==================== 消息持久化 ====================

    /**
     * 追加一条消息并维护会话计数;首条用户消息自动生成标题
     */
    public void appendMessage(Long sessionId, String role, String content) {
        AiSession session = sessionMapper.selectById(sessionId);
        if (session == null) {
            log.warn("会话不存在,消息丢弃: sessionId={}", sessionId);
            return;
        }

        // 第一条用户消息 → 自动起标题(取前 20 字,面试点:避免"新对话"一堆)
        if (session.getMessageCount() == 0 && "user".equals(role)) {
            String title = content.length() > 20 ? content.substring(0, 20) + "…" : content;
            session.setTitle(title);
        }

        AiMessage message = new AiMessage();
        message.setSessionId(sessionId);
        message.setRole(role);
        message.setContent(content);
        messageMapper.insert(message);

        session.setMessageCount(session.getMessageCount() == null ? 1 : session.getMessageCount() + 1);
        sessionMapper.updateById(session);
    }

    /** 某会话的全部消息(按发消息顺序) */
    public List<AiMessage> listMessages(Long sessionId) {
        return messageMapper.selectList(
                Wrappers.<AiMessage>lambdaQuery()
                        .eq(AiMessage::getSessionId, sessionId)
                        .orderByAsc(AiMessage::getId));
    }

    // ==================== 上下文组装(记忆生效的关键) ====================

    /**
     * 把最近 limit 条历史消息转成 Spring AI 的 Message 列表(时间正序)。
     *
     * 为什么用最近 N 条而不是全部:历史越长 token 越贵、模型越"分心",
     * 取最近一段既省钱又保效果(很多项目叫"滑动窗口记忆")。
     *
     * tool 角色的消息是工具调用中间过程,不携带,避免把内部过程暴露给模型。
     */
    public List<Message> buildHistory(Long sessionId, int limit) {
        List<AiMessage> rows = messageMapper.selectList(
                Wrappers.<AiMessage>lambdaQuery()
                        .eq(AiMessage::getSessionId, sessionId)
                        .ne(AiMessage::getRole, "tool")   // 工具中间过程不入上下文
                        .orderByDesc(AiMessage::getId)     // 先倒序取最新 N 条
                        .last("LIMIT " + limit));
        Collections.reverse(rows); // 再转回时间正序

        List<Message> history = new ArrayList<>();
        for (AiMessage row : rows) {
            if ("user".equals(row.getRole())) {
                history.add(new UserMessage(row.getContent()));
            } else if ("assistant".equals(row.getRole())) {
                history.add(new AssistantMessage(row.getContent()));
            }
        }
        return history;
    }
}
