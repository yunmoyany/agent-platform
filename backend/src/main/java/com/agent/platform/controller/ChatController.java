package com.agent.platform.controller;

import com.agent.platform.dto.ChatRequest;
import com.agent.platform.service.ChatService;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

/**
 * 对话接口(阶段 1:SSE 流式输出;阶段 3:支持多会话)
 *
 * 用 POST + text/event-stream(不用 EventSource,因为要传消息体)。
 * 前端用 fetch 读流,逐块渲染,实现"打字机效果"。
 */
@RestController
@RequestMapping("/api/chat")
public class ChatController {

    /** 对话业务逻辑(会话记忆、工具调用都在它内部完成) */
    private final ChatService chatService;

    /** 构造器注入 ChatService */
    public ChatController(ChatService chatService) {
        this.chatService = chatService;
    }

    /**
     * 流式对话
     * 请求体:{"message":"你好","sessionId":1}(sessionId 可空,空则自动新建会话)
     * 响应:text/event-stream,每块形如 data:{"content":"XXX"}
     */
    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> stream(@RequestBody ChatRequest request) {
        return chatService.chatStream(request.getMessage(), request.getSessionId());
    }
}
