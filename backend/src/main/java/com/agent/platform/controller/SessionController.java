package com.agent.platform.controller;

import com.agent.platform.entity.AiMessage;
import com.agent.platform.entity.AiSession;
import com.agent.platform.service.HistoryService;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 会话接口(阶段 3:多会话 + 历史持久化)
 *
 * 前端聊天页左侧的会话列表、切换会话加载历史,都打这套接口。
 */
@RestController
@RequestMapping("/api/session")
public class SessionController {

    /** 会话记忆业务逻辑(会话/消息的持久化) */
    private final HistoryService historyService;

    /** 构造器注入 HistoryService */
    public SessionController(HistoryService historyService) {
        this.historyService = historyService;
    }

    /** 会话列表(最近更新的排前面) */
    @GetMapping("/list")
    public List<AiSession> list() {
        return historyService.listSessions();
    }

    /** 新建会话 */
    @PostMapping("/create")
    public AiSession create() {
        return historyService.createSession();
    }

    /** 某会话的全部历史消息 */
    @GetMapping("/{id}/messages")
    public List<AiMessage> messages(@PathVariable Long id) {
        return historyService.listMessages(id);
    }

    /** 删除会话(消息一并删除) */
    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable Long id) {
        historyService.deleteSession(id);
        return Map.of("ok", true);
    }
}
