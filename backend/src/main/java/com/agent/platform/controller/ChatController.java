package com.agent.platform.controller;

import com.agent.platform.common.Result;
import com.agent.platform.dto.ChatRequest;
import com.agent.platform.dto.ChatStopRequest;
import com.agent.platform.security.SecurityUtils;
import com.agent.platform.service.ChatService;
import com.agent.platform.tool.AgentTools;
import jakarta.validation.Valid;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/chat")
public class ChatController {

    private final ChatService chatService;

    public ChatController(ChatService chatService) {
        this.chatService = chatService;
    }

    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<Object>> stream(@Valid @RequestBody ChatRequest request) {
        return chatService.chatStream(SecurityUtils.currentUserId(), request);
    }

    /**
     * Resumable stream endpoint: replays persisted events with {@code seq > lastSeq} and, while the
     * original turn is still live on this instance, tails newly emitted events in real time.
     */
    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<Object>> resumeStream(
            @RequestParam("resumeCheckpointKey") String resumeCheckpointKey,
            @RequestParam(value = "lastSeq", defaultValue = "0") int lastSeq) {
        return chatService.resumeStream(SecurityUtils.currentUserId(), resumeCheckpointKey, lastSeq);
    }

    /** Explicit user stop (distinct from disconnect): disposes upstream immediately and releases the turn lock. */
    @PostMapping("/stop")
    public Result<Map<String, Object>> stopStream(@Valid @RequestBody ChatStopRequest request) {
        boolean stopped = chatService.stopStream(SecurityUtils.currentUserId(), request.getCheckpointKey());
        return Result.ok(Map.of("stopped", stopped));
    }

    @GetMapping("/tools/catalog")
    public Result<List<Map<String, String>>> builtinToolCatalog() {
        return Result.ok(AgentTools.catalog());
    }
}
