package com.agent.platform.service;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorTextSanitizer;
import com.agent.platform.common.TraceIdFilter;
import com.agent.platform.dto.ChatRequest;
import com.agent.platform.entity.AiAgent;
import com.agent.platform.entity.AiMessage;
import com.agent.platform.entity.AiModelProvider;
import com.agent.platform.entity.AiSession;
import com.agent.platform.tool.AgentTools;
import com.agent.platform.tool.ObservableToolCallback;
import com.agent.platform.tool.SandboxAgentTools;
import com.agent.platform.tool.ToolExecutionContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Service;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.time.Duration;

/**
 * Full-lifecycle Agent Chat Orchestrator:
 *   1. Resolves Agent profile (System Prompt, Model, Tools, MCP Servers, Knowledge Bases)
 *   2. Loads sliding-window history strictly BEFORE current user message (fixes v1 duplicate-prompt bug)
 *   3. Wraps every Built-in / RAG / MCP tool with ObservableToolCallback
 *   4. Streams structured SSE events: meta -> tool_start/tool_end/citation -> token -> done/error
 *   5. Persists full assistant reply with tool_calls_json, citations_json, tokens & latency
 */
@Slf4j
@Service
public class ChatService {

    private final AgentService agentService;
    private final ModelProviderService providerService;
    private final DynamicChatModelFactory chatModelFactory;
    private final HistoryService historyService;
    private final KnowledgeBaseService kbService;
    private final McpClientService mcpClientService;
    private final ToolLogService toolLogService;
    private final HitlApprovalService hitlApprovalService;
    private final AgentTools agentTools;
    private final ObjectMapper objectMapper;
    private final SessionTurnLockRegistry turnLockRegistry;

    /** Optional sandbox tool bean; wired via setter so existing 11-arg constructor callers stay source-compatible. */
    private SandboxAgentTools sandboxAgentTools;

    @Autowired(required = false)
    public void setSandboxAgentTools(SandboxAgentTools sandboxAgentTools) {
        this.sandboxAgentTools = sandboxAgentTools;
    }

    /** Maximum wait for any model response chunk before the stream is terminated as a timeout. */
    private static final Duration MODEL_RESPONSE_TIMEOUT = Duration.ofSeconds(180);

    public ChatService(AgentService agentService,
                       ModelProviderService providerService,
                       DynamicChatModelFactory chatModelFactory,
                       HistoryService historyService,
                       KnowledgeBaseService kbService,
                       McpClientService mcpClientService,
                       ToolLogService toolLogService,
                       HitlApprovalService hitlApprovalService,
                       AgentTools agentTools,
                       ObjectMapper objectMapper,
                       SessionTurnLockRegistry turnLockRegistry) {
        this.agentService = agentService;
        this.providerService = providerService;
        this.chatModelFactory = chatModelFactory;
        this.historyService = historyService;
        this.kbService = kbService;
        this.mcpClientService = mcpClientService;
        this.toolLogService = toolLogService;
        this.hitlApprovalService = hitlApprovalService;
        this.agentTools = agentTools;
        this.objectMapper = objectMapper;
        this.turnLockRegistry = turnLockRegistry;
    }

    public Flux<ServerSentEvent<Object>> chatStream(Long userId, ChatRequest req) {
        // Defer all assembly/subscription to subscription time so a BusinessException or any
        // assembly failure becomes a single SSE `error` event instead of a synchronous MVC exception.
        // Bean Validation of the request body still fails earlier at the Controller `@Valid` layer.
        return Flux.defer(() -> {
            try {
                return assembleStream(userId, req);
            } catch (BusinessException be) {
                log.warn("Chat assembly rejected [code={}]: {}", be.getErrorCode().getCode(), be.getMessage());
                return Flux.just(buildErrorEvent(be.getErrorCode().getCode(), friendlyErrorMessage(be)));
            } catch (Exception e) {
                log.error("Chat assembly failed: {}", e.getMessage(), e);
                return Flux.just(buildErrorEvent(5001, "模型请求异常，请稍后重试"));
            }
        });
    }

    private Flux<ServerSentEvent<Object>> assembleStream(Long userId, ChatRequest req) {
        String traceId = MDC.get(TraceIdFilter.TRACE_ID_KEY);
        if (traceId == null) traceId = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        final String finalTraceId = traceId;
        final long startMs = System.currentTimeMillis();

        // 1. Resolve Agent & Model Provider
        AiAgent agent = agentService.resolveForChat(userId, req.getAgentId());
        Long providerId = req.getProviderId() != null ? req.getProviderId() : agent.getProviderId();
        AiModelProvider provider = providerService.resolveProvider(userId, providerId);
        String effectiveModel = (req.getModelName() != null && !req.getModelName().isBlank())
                ? req.getModelName().trim()
                : (agent.getModelName() != null && !agent.getModelName().isBlank()
                ? agent.getModelName() : provider.getDefaultModel());

        // 2. Ensure Session exists (user-scoped)
        AiSession session = historyService.getOwnedSession(userId, req.getSessionId());
        if (session == null) {
            session = historyService.createSession(userId, agent.getId(), effectiveModel);
        }
        final Long sessionId = session.getId();

        // 3. Reentrancy guard: another turn on the same session is still streaming.
        if (!turnLockRegistry.tryAcquire(userId, sessionId)) {
            return Flux.just(buildErrorEvent(
                    SessionTurnLockRegistry.TURN_IN_PROGRESS_CODE, "当前会话正在生成回复，请稍后再试"));
        }

        try {
            // 4. Create reactive SSE sink & per-turn observability context BEFORE assembling tools/client.
            Sinks.Many<ServerSentEvent<Object>> sink = Sinks.many().unicast().onBackpressureBuffer();
            ToolExecutionContext ctx = new ToolExecutionContext(userId, sessionId, finalTraceId, sink);

            List<ToolCallback> callbacks = buildTurnTools(userId, agent, ctx);
            ChatClient chatClient = chatModelFactory.createChatClient(provider, effectiveModel, agent.getTemperature());

            // 5. Persist current user message & load strictly PRIOR history
            AiMessage userMsg = historyService.appendUserMessage(userId, sessionId, req.getMessage(), agent.getId(), effectiveModel);
            int maxHistory = agent.getMaxHistory() == null ? 20 : agent.getMaxHistory();
            List<Message> history = historyService.buildHistory(sessionId, maxHistory, userMsg.getId());

            // Immediately emit `meta` so frontend syncs sessionId & model cleanly
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("sessionId", sessionId);
            meta.put("agentId", agent.getId());
            meta.put("agentName", agent.getName());
            meta.put("model", effectiveModel);
            meta.put("provider", provider.getName());
            meta.put("traceId", finalTraceId);
            ctx.emit("meta", meta);

            StringBuilder fullText = new StringBuilder();
            AtomicInteger promptTokens = new AtomicInteger(0);
            AtomicInteger completionTokens = new AtomicInteger(0);

            ChatClient.ChatClientRequestSpec promptSpec = chatClient.prompt();
            if (agent.getSystemPrompt() != null && !agent.getSystemPrompt().isBlank()) {
                promptSpec.system(agent.getSystemPrompt());
            }
            if (!history.isEmpty()) {
                promptSpec.messages(history);
            }
            promptSpec.user(req.getMessage());
            if (!callbacks.isEmpty()) {
                promptSpec.toolCallbacks(callbacks);
            }

            // Run model stream on boundedElastic so blocking tool/HTTP calls never stall event loop;
            // terminate the turn if no response chunk arrives within the hang timeout.
            Flux<ChatResponse> modelFlux = promptSpec.stream().chatResponse()
                    .subscribeOn(Schedulers.boundedElastic())
                    .timeout(MODEL_RESPONSE_TIMEOUT);
            AtomicBoolean finalized = new AtomicBoolean(false);

            Disposable upstream = modelFlux.subscribe(
                    chatResp -> {
                        if (chatResp.getMetadata() != null && chatResp.getMetadata().getUsage() != null) {
                            Usage usage = chatResp.getMetadata().getUsage();
                            if (usage.getPromptTokens() != null && usage.getPromptTokens() > 0) {
                                promptTokens.set(usage.getPromptTokens());
                            }
                            if (usage.getCompletionTokens() != null && usage.getCompletionTokens() > 0) {
                                completionTokens.set(usage.getCompletionTokens());
                            }
                        }
                        if (chatResp.getResult() != null && chatResp.getResult().getOutput() != null) {
                            String delta = chatResp.getResult().getOutput().getText();
                            if (delta != null && !delta.isEmpty()) {
                                fullText.append(delta);
                                ctx.emit("token", Map.of("content", delta));
                            }
                        }
                    },
                    err -> {
                        if (!finalized.compareAndSet(false, true)) return;
                        cancelPendingApproval(ctx);
                        long latency = System.currentTimeMillis() - startMs;
                        String msg = friendlyErrorMessage(err);
                        log.error("Chat stream error [session={}, trace={}]: {}", sessionId, finalTraceId, msg);
                        String persistedText = !fullText.isEmpty() ? fullText.toString() : ("抱歉，请求失败: " + msg);
                        AiMessage saved = historyService.appendAssistantMessage(userId, sessionId, persistedText,
                                toJsonSafe(ctx.getToolCalls()), toJsonSafe(ctx.getCitations()),
                                promptTokens.get(), completionTokens.get(), latency);
                        if (saved != null) {
                            toolLogService.backfillMessageId(userId, sessionId, finalTraceId, saved.getId());
                        }
                        ctx.emit("error", Map.of("code", 5001, "message", msg));
                        sink.tryEmitComplete();
                    },
                    () -> {
                        if (!finalized.compareAndSet(false, true)) return;
                        long latency = System.currentTimeMillis() - startMs;
                        int pTok = promptTokens.get();
                        int cTok = completionTokens.get();
                        // Fallback token estimate if provider omits stream usage
                        if (pTok == 0 && cTok == 0) {
                            pTok = Math.max(1, req.getMessage().length() / 2);
                            cTok = Math.max(1, fullText.length() / 2);
                        }
                        AiMessage saved = historyService.appendAssistantMessage(
                                userId, sessionId, fullText.toString(),
                                toJsonSafe(ctx.getToolCalls()), toJsonSafe(ctx.getCitations()),
                                pTok, cTok, latency);
                        if (saved != null) {
                            toolLogService.backfillMessageId(userId, sessionId, finalTraceId, saved.getId());
                        }

                        Map<String, Object> donePayload = new LinkedHashMap<>();
                        donePayload.put("sessionId", sessionId);
                        donePayload.put("messageId", saved == null ? null : saved.getId());
                        donePayload.put("promptTokens", pTok);
                        donePayload.put("completionTokens", cTok);
                        donePayload.put("totalTokens", pTok + cTok);
                        donePayload.put("latencyMs", latency);
                        ctx.emit("done", donePayload);
                        sink.tryEmitComplete();
                    }
            );

            // doFinally releases the turn lock on complete / error / cancel (all three paths).
            return sink.asFlux()
                    .doFinally(sig -> turnLockRegistry.release(userId, sessionId))
                    .doOnCancel(() -> {
                        cancelPendingApproval(ctx);
                        upstream.dispose();
                        if (finalized.compareAndSet(false, true)) {
                            long latency = System.currentTimeMillis() - startMs;
                            log.info("SSE client disconnected; disposed upstream stream [session={}, trace={}, partialChars={}]",
                                    sessionId, finalTraceId, fullText.length());
                            if (!fullText.isEmpty() || !ctx.getToolCalls().isEmpty()) {
                                AiMessage saved = historyService.appendAssistantMessage(
                                        userId, sessionId, fullText.toString(),
                                        toJsonSafe(ctx.getToolCalls()), toJsonSafe(ctx.getCitations()),
                                        promptTokens.get(), completionTokens.get(), latency);
                                if (saved != null) {
                                    toolLogService.backfillMessageId(userId, sessionId, finalTraceId, saved.getId());
                                }
                            }
                        }
                    });
        } catch (RuntimeException e) {
            // Assembly failed after acquiring the lock: release it before the defer layer turns it into an error event.
            turnLockRegistry.release(userId, sessionId);
            throw e;
        }
    }

    private ServerSentEvent<Object> buildErrorEvent(int code, String message) {
        return ServerSentEvent.builder()
                .event("error")
                .data(Map.of("code", code, "message", message))
                .build();
    }

    String friendlyErrorMessage(Throwable err) {
        if (err == null) {
            return "模型请求异常";
        }
        Throwable t = (err instanceof java.util.concurrent.CompletionException && err.getCause() != null)
                ? err.getCause() : err;
        if (t instanceof java.util.concurrent.TimeoutException
                || (t.getClass().getSimpleName() != null && t.getClass().getSimpleName().contains("Timeout"))) {
            return "模型响应超时，请稍后重试";
        }
        if (t instanceof BusinessException be) {
            return ErrorTextSanitizer.scrubSensitive(be.getMessage(), "模型请求异常");
        }
        // Generic network / HTTP / provider exceptions can embed internal hosts, ports, URLs with API keys, etc.
        return "模型请求异常";
    }

    /**
     * Wakes every HITL approval still suspended in this turn so the blocked tool thread does not stay
     * pinned on the future until the 120s timeout. Invoked on SSE disconnect and on stream error.
     */
    private void cancelPendingApproval(ToolExecutionContext ctx) {
        if (hitlApprovalService == null || ctx == null) return;
        for (String approvalId : ctx.getPendingApprovalIds()) {
            try {
                hitlApprovalService.cancelPending(approvalId);
            } catch (Exception e) {
                log.warn("Failed to cancel HITL approval {}: {}", approvalId, e.getMessage());
            }
        }
    }

    private List<ToolCallback> buildTurnTools(Long userId, AiAgent agent, ToolExecutionContext ctx) {
        List<ToolCallback> result = new ArrayList<>();
        Set<String> approvalTools = new HashSet<>(agentService.parseStringList(agent.getApprovalToolsJson()));

        // 1. Built-in @Tool callbacks filtered by Agent's enabledTools
        Set<String> enabledBuiltins = new HashSet<>(agentService.parseStringList(agent.getEnabledToolsJson()));
        if (!enabledBuiltins.isEmpty()) {
            for (ToolCallback cb : ToolCallbacks.from(agentTools)) {
                String name = cb.getToolDefinition().name();
                if (enabledBuiltins.contains(name)) {
                    boolean needApproval = approvalTools.contains(name);
                    result.add(new ObservableToolCallback(cb, "BUILTIN", needApproval, ctx, toolLogService, hitlApprovalService));
                }
            }
            if (sandboxAgentTools != null) {
                for (ToolCallback cb : ToolCallbacks.from(sandboxAgentTools)) {
                    String name = cb.getToolDefinition().name();
                    if (enabledBuiltins.contains(name)) {
                        boolean needApproval = approvalTools.contains(name);
                        result.add(new ObservableToolCallback(cb, "BUILTIN", needApproval, ctx, toolLogService, hitlApprovalService));
                    }
                }
            }
        }

        // 2. Dynamic RAG Tool (strict multi-tenant KB scoping: built-in agents search current user's own KBs)
        List<Long> configuredKbIds = agentService.parseLongList(agent.getKbIdsJson());
        List<Long> ownedKbIds = kbService.filterOwnedKbIds(userId, configuredKbIds);
        if (enabledBuiltins.contains("searchKnowledgeBase") || !ownedKbIds.isEmpty()) {
            int topK = agent.getRagTopK() == null ? 5 : agent.getRagTopK();
            double threshold = agent.getRagThreshold() == null ? 0.35 : agent.getRagThreshold();
            ToolCallback ragCb = createRagToolCallback(userId, ownedKbIds, topK, threshold, ctx);
            result.add(new ObservableToolCallback(ragCb, "RAG", approvalTools.contains("searchKnowledgeBase"),
                    ctx, toolLogService, hitlApprovalService));
        }

        // 3. External MCP Server Tools
        List<Long> mcpIds = agentService.parseLongList(agent.getMcpServerIdsJson());
        if (!mcpIds.isEmpty()) {
            boolean approveAllMcp = approvalTools.contains("__MCP__");
            for (ToolCallback mcpCb : mcpClientService.buildToolCallbacks(userId, mcpIds)) {
                boolean needApproval = approveAllMcp || approvalTools.contains(mcpCb.getToolDefinition().name());
                result.add(new ObservableToolCallback(mcpCb, "MCP", needApproval, ctx, toolLogService, hitlApprovalService));
            }
        }

        return result;
    }

    private ToolCallback createRagToolCallback(Long userId, List<Long> kbIds, int topK, double threshold,
                                               ToolExecutionContext ctx) {
        String schema = """
                {"type":"object","properties":{"query":{"type":"string","description":"用于知识库混合检索的关键词或完整问题"}},"required":["query"]}
                """;
        ToolDefinition def = DefaultToolDefinition.builder()
                .name("searchKnowledgeBase")
                .description("混合检索平台知识库（千问向量 + 关键词 RRF 融合），返回高相关度文档片段与来源。当问题涉及已上传文档或内部资料时必须调用。")
                .inputSchema(schema)
                .build();

        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return def;
            }

            @Override
            public String call(String toolInput) {
                String query = extractQueryParam(toolInput);
                List<HybridSearchFusion.FusedHit> hits = kbService.search(
                        userId, kbIds.isEmpty() ? null : kbIds, query, topK, threshold, "HYBRID_RERANK");
                if (hits.isEmpty()) {
                    return "知识库中未检索到达到相关度阈值的内容。";
                }
                ctx.recordCitations(hits);
                StringBuilder sb = new StringBuilder("知识库检索命中结果（按综合相关度排序）:\n");
                for (int i = 0; i < hits.size(); i++) {
                    HybridSearchFusion.FusedHit h = hits.get(i);
                    sb.append(i + 1)
                            .append(". [来源: ").append(h.getFilename())
                            .append(" #").append(h.getChunkIndex())
                            .append(" | 相关度 ").append(Math.round(h.getScore() * 100)).append("%] ")
                            .append(h.getContent()).append("\n");
                }
                return sb.toString().trim();
            }
        };
    }

    private String extractQueryParam(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) return "";
        try {
            JsonNode n = objectMapper.readTree(rawJson);
            if (n.has("query")) return n.get("query").asText();
        } catch (Exception ignored) {
        }
        return rawJson;
    }

    private String toJsonSafe(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            return "[]";
        }
    }
}
