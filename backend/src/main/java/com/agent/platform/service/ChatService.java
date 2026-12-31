package com.agent.platform.service;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorTextSanitizer;
import com.agent.platform.common.TraceIdFilter;
import com.agent.platform.dto.ChatRequest;
import com.agent.platform.entity.AiAgent;
import com.agent.platform.entity.AiCheckpointEvent;
import com.agent.platform.entity.AiCheckpointStream;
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
import org.springframework.beans.factory.annotation.Value;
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
import reactor.core.publisher.Mono;
import reactor.core.publisher.SignalType;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;
import reactor.util.concurrent.Queues;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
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

    /** Optional resumable-stream control plane; wired via setter for the same compatibility reason. */
    private CheckpointStreamService checkpointStreamService;

    /**
     * How long a disconnected SSE client may reconnect and resume the still-running upstream before
     * the turn is suspended (and upstream disposed). 0 disables the grace period (legacy semantics).
     */
    @Value("${app.checkpoint.stream-disconnect-grace-ms:5000}")
    private long disconnectGraceMs = 5000L;

    /** SSE error codes for the resume endpoint. */
    public static final int RESUME_UNAVAILABLE_CODE = 4091;
    public static final int RESUME_CONFLICT_CODE = 4092;
    public static final int RESUME_NOT_FOUND_CODE = 4041;

    /** Live turns on this JVM keyed by checkpointKey, used for same-process live reconnect. */
    private final Map<String, ActiveStream> liveStreams = new ConcurrentHashMap<>();

    @Autowired(required = false)
    public void setSandboxAgentTools(SandboxAgentTools sandboxAgentTools) {
        this.sandboxAgentTools = sandboxAgentTools;
    }

    @Autowired(required = false)
    public void setCheckpointStreamService(CheckpointStreamService checkpointStreamService) {
        this.checkpointStreamService = checkpointStreamService;
    }

    /** Visible for tests; 0 or negative restores the legacy immediate-dispose-on-cancel behaviour. */
    public void setDisconnectGraceMs(long disconnectGraceMs) {
        this.disconnectGraceMs = disconnectGraceMs;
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

        ActiveStream activeRef = null;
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

            StringBuilder fullText = new StringBuilder();
            AtomicInteger promptTokens = new AtomicInteger(0);
            AtomicInteger completionTokens = new AtomicInteger(0);

            // 5b. Open resumable-stream control row (best-effort; falls back to live-only stream on failure)
            final ActiveStream active = openActiveStream(userId, sessionId, agent.getId(), finalTraceId,
                    userMsg.getId(), ctx, fullText, promptTokens, completionTokens, startMs);
            activeRef = active;
            if (active != null) {
                ctx.setEventPublisher((name, data) -> publishEvent(active, name, data));
            }

            // Immediately emit `meta` so frontend syncs sessionId & model cleanly
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("sessionId", sessionId);
            meta.put("agentId", agent.getId());
            meta.put("agentName", agent.getName());
            meta.put("model", effectiveModel);
            meta.put("provider", provider.getName());
            meta.put("traceId", finalTraceId);
            if (active != null) {
                meta.put("checkpointKey", active.checkpointKey);
            }
            ctx.emit("meta", meta);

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
            AtomicBoolean finalized = active == null ? new AtomicBoolean(false) : active.finalized;
            final String checkpointKey = active == null ? null : active.checkpointKey;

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
                        if (active != null) {
                            if (saved != null) safeUpdateAssistantMessageId(active.checkpointKey, saved.getId());
                            finishActiveStream(active, CheckpointStreamService.STATE_RESUME_FAILED, msg);
                            completeActive(active);
                            turnLockRegistry.release(userId, sessionId);
                        }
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
                        if (checkpointKey != null) {
                            donePayload.put("checkpointKey", checkpointKey);
                        }
                        ctx.emit("done", donePayload);
                        if (active != null) {
                            if (saved != null) safeUpdateAssistantMessageId(active.checkpointKey, saved.getId());
                            finishActiveStream(active, CheckpointStreamService.STATE_RESUMED, null);
                            completeActive(active);
                            turnLockRegistry.release(userId, sessionId);
                        }
                        sink.tryEmitComplete();
                    }
            );
            if (active != null) {
                active.upstream = upstream;
            }

            if (active == null) {
                // Legacy path (no checkpoint service): disconnect immediately disposes upstream and the
                // doFinally hook releases the turn lock on every terminal signal.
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
            }

            // Grace path: a client disconnect keeps the upstream + turn lock alive for a grace period
            // so a reconnect can replay + tail the live stream (S1). The lock is released when the
            // turn finishes, is explicitly stopped, or the grace period expires.
            return sink.asFlux()
                    .doFinally(sig -> {
                        if (sig != SignalType.CANCEL) {
                            turnLockRegistry.release(userId, sessionId);
                        }
                    })
                    .doOnCancel(() -> scheduleDisconnectGrace(active));
        } catch (RuntimeException e) {
            // Assembly failed after acquiring the lock: release it before the defer layer turns it into an error event.
            if (activeRef != null && activeRef.finalized.compareAndSet(false, true)) {
                finishActiveStream(activeRef, CheckpointStreamService.STATE_RESUME_FAILED, e.getMessage());
                completeActive(activeRef);
            }
            turnLockRegistry.release(userId, sessionId);
            throw e;
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Resumable stream helpers (P1: same-process disconnect grace + replay + live tail)
    // ---------------------------------------------------------------------------------------------

    /** Live state of one in-flight stream on this JVM, referenced by checkpointKey. */
    private static final class ActiveStream {
        final String checkpointKey;
        final Long userId;
        final Long sessionId;
        final ToolExecutionContext ctx;
        final StringBuilder fullText;
        final AtomicInteger promptTokens;
        final AtomicInteger completionTokens;
        final long startMs;
        final AtomicBoolean finalized = new AtomicBoolean(false);
        final AtomicBoolean detached = new AtomicBoolean(false);
        final Set<Sinks.Many<ServerSentEvent<Object>>> tails = ConcurrentHashMap.newKeySet();
        final Object lock = new Object();
        final Object emitLock = new Object();
        volatile boolean stopped;
        volatile Disposable upstream;
        volatile Disposable graceTimer;

        ActiveStream(String checkpointKey, Long userId, Long sessionId, ToolExecutionContext ctx,
                     StringBuilder fullText, AtomicInteger promptTokens, AtomicInteger completionTokens,
                     long startMs) {
            this.checkpointKey = checkpointKey;
            this.userId = userId;
            this.sessionId = sessionId;
            this.ctx = ctx;
            this.fullText = fullText;
            this.promptTokens = promptTokens;
            this.completionTokens = completionTokens;
            this.startMs = startMs;
        }
    }

    private ActiveStream openActiveStream(Long userId, Long sessionId, Long agentId, String traceId,
                                          Long userMessageId, ToolExecutionContext ctx,
                                          StringBuilder fullText, AtomicInteger promptTokens,
                                          AtomicInteger completionTokens, long startMs) {
        if (checkpointStreamService == null) {
            return null;
        }
        try {
            String key = checkpointStreamService.openStream(userId, sessionId, agentId, traceId, userMessageId);
            if (key == null || key.isBlank()) {
                return null;
            }
            ActiveStream active = new ActiveStream(key, userId, sessionId, ctx, fullText,
                    promptTokens, completionTokens, startMs);
            liveStreams.put(key, active);
            return active;
        } catch (Exception e) {
            log.warn("Failed to open resumable stream checkpoint; falling back to live-only stream: {}", e.getMessage());
            return null;
        }
    }

    /**
     * Persists one SSE event to the checkpoint log and fans it out to any live reconnected tails.
     * Returns the assigned seq (or null when persistence is unavailable / rejected).
     */
    private Integer publishEvent(ActiveStream active, String eventName, Object data) {
        if (checkpointStreamService == null) {
            return null;
        }
        synchronized (active.emitLock) {
            int seq;
            try {
                seq = checkpointStreamService.appendEvent(active.checkpointKey, eventName, data);
            } catch (Exception e) {
                log.debug("appendEvent failed [key={}, event={}]: {}", active.checkpointKey, eventName, e.getMessage());
                return null;
            }
            if (seq <= 0) {
                return null;
            }
            ServerSentEvent<Object> persisted = ServerSentEvent.builder()
                    .id(String.valueOf(seq))
                    .event(eventName)
                    .data(data)
                    .build();
            for (Sinks.Many<ServerSentEvent<Object>> tail : active.tails) {
                tail.tryEmitNext(persisted);
            }
            return seq;
        }
    }

    private void scheduleDisconnectGrace(ActiveStream active) {
        if (active == null || active.stopped) return;
        synchronized (active.lock) {
            if (active.finalized.get() || active.stopped) return;
            active.detached.set(true);
            Disposable existing = active.graceTimer;
            if (existing != null && !existing.isDisposed()) {
                existing.dispose();
            }
            long graceMs = disconnectGraceMs;
            if (graceMs <= 0) {
                // Caller runs on the cancel path; keep cleanup synchronous but outside the lock.
                active.graceTimer = null;
            } else {
                active.graceTimer = Mono.delay(Duration.ofMillis(graceMs))
                        .publishOn(Schedulers.boundedElastic())
                        .subscribe(tick -> onGraceExpired(active),
                                err -> log.warn("Disconnect grace timer failed [key={}]: {}",
                                        active.checkpointKey, err.getMessage()));
                return;
            }
        }
        onGraceExpired(active);
    }

    private void onGraceExpired(ActiveStream active) {
        if (active == null || active.stopped) return;
        synchronized (active.lock) {
            if (active.finalized.get() || active.stopped || !active.detached.get()) {
                return;
            }
            if (!active.finalized.compareAndSet(false, true)) {
                return;
            }
        }
        cancelPendingApproval(active.ctx);
        if (active.upstream != null) {
            active.upstream.dispose();
        }
        log.info("SSE client stayed disconnected beyond grace ({} ms); suspending stream [key={}, session={}, partialChars={}]",
                disconnectGraceMs, active.checkpointKey, active.sessionId, active.fullText.length());
        persistPartialMessage(active);
        finishActiveStream(active, CheckpointStreamService.STATE_SUSPENDED, "client disconnected");
        completeActive(active);
        turnLockRegistry.release(active.userId, active.sessionId);
    }

    /**
     * Explicit user stop: disposes the upstream immediately, persists the partial answer and releases
     * the turn lock. Unlike a network disconnect, this never enters the grace period.
     */
    public boolean stopStream(Long userId, String checkpointKey) {
        if (checkpointKey == null || checkpointKey.isBlank()) {
            return false;
        }
        ActiveStream active = liveStreams.get(checkpointKey);
        if (active == null || !Objects.equals(active.userId, userId)) {
            if (checkpointStreamService != null) {
                try {
                    AiCheckpointStream row = checkpointStreamService.findOwned(checkpointKey, userId);
                    return row != null && CheckpointStreamService.TERMINAL_STATES.contains(row.getState());
                } catch (Exception e) {
                    log.warn("stopStream lookup failed [key={}]: {}", checkpointKey, e.getMessage());
                }
            }
            return false;
        }
        synchronized (active.lock) {
            if (active.stopped || !active.finalized.compareAndSet(false, true)) {
                return false;
            }
            active.stopped = true;
            Disposable timer = active.graceTimer;
            if (timer != null && !timer.isDisposed()) {
                timer.dispose();
            }
        }
        cancelPendingApproval(active.ctx);
        if (active.upstream != null) {
            active.upstream.dispose();
        }
        log.info("Explicit stop requested [key={}, session={}, partialChars={}]",
                checkpointKey, active.sessionId, active.fullText.length());
        persistPartialMessage(active);
        finishActiveStream(active, CheckpointStreamService.STATE_STOPPED, "stopped by user");
        completeActive(active);
        active.ctx.complete();
        turnLockRegistry.release(active.userId, active.sessionId);
        return true;
    }

    /**
     * Streams resumable output for a checkpoint owned by {@code userId}, replaying persisted events
     * with {@code seq > lastSeq}. When the originating turn is still live on this JVM the response
     * also tails newly produced events in real time (LIVE_RECONNECT); otherwise only already
     * persisted events are replayed and the flux completes.
     */
    public Flux<ServerSentEvent<Object>> resumeStream(Long userId, String checkpointKey, int lastSeq) {
        return Flux.defer(() -> {
            try {
                if (checkpointStreamService == null) {
                    return Flux.just(buildErrorEvent(RESUME_UNAVAILABLE_CODE, "当前服务未启用断点续传"));
                }
                if (checkpointKey == null || checkpointKey.isBlank()) {
                    return Flux.just(buildErrorEvent(RESUME_NOT_FOUND_CODE, "续传会话不存在或无权访问"));
                }
                AiCheckpointStream row = checkpointStreamService.findOwned(checkpointKey, userId);
                if (row == null) {
                    return Flux.just(buildErrorEvent(RESUME_NOT_FOUND_CODE, "续传会话不存在或无权访问"));
                }
                int safeLast = Math.max(0, lastSeq);
                ActiveStream live = liveStreams.get(checkpointKey);
                boolean isLive = live != null && Objects.equals(live.userId, userId)
                        && !live.finalized.get()
                        && CheckpointStreamService.ACTIVE_STATES.contains(row.getState());
                if (isLive) {
                    return buildLiveResume(live, row, userId, safeLast);
                }
                if (CheckpointStreamService.ACTIVE_STATES.contains(row.getState())) {
                    // Live upstream belongs to another instance (or its lease has not been swept yet).
                    return Flux.just(buildErrorEvent(RESUME_CONFLICT_CODE, "该流正在其他实例处理中，请稍后重试"));
                }
                return buildReplayOnlyResume(row, userId, safeLast);
            } catch (Exception e) {
                log.error("Resume stream failed [key={}]: {}", checkpointKey, e.getMessage(), e);
                return Flux.just(buildErrorEvent(5001, "续流恢复失败，请稍后重试"));
            }
        });
    }

    private Flux<ServerSentEvent<Object>> buildLiveResume(ActiveStream active, AiCheckpointStream row,
                                                           Long userId, int lastSeq) {
        return Flux.defer(() -> {
            Sinks.Many<ServerSentEvent<Object>> tailSink = Sinks.many().unicast()
                    .onBackpressureBuffer(Queues.<ServerSentEvent<Object>>unbounded().get());
            boolean stillLive;
            synchronized (active.lock) {
                stillLive = !active.finalized.get() && !active.stopped;
                if (stillLive) {
                    active.detached.set(false);
                    Disposable timer = active.graceTimer;
                    if (timer != null && !timer.isDisposed()) {
                        timer.dispose();
                    }
                    active.graceTimer = null;
                    active.tails.add(tailSink);
                }
            }
            if (!stillLive) {
                tailSink.tryEmitComplete();
                return buildReplayOnlyResume(row, userId, lastSeq);
            }

            try {
                AtomicInteger cursor = new AtomicInteger(lastSeq);
                List<ServerSentEvent<Object>> replay = loadReplayEvents(active.checkpointKey, userId, lastSeq, cursor);

                Map<String, Object> meta = new LinkedHashMap<>();
                meta.put("sessionId", row.getSessionId() == null ? active.sessionId : row.getSessionId());
                meta.put("agentId", row.getAgentId());
                meta.put("traceId", row.getTraceId() == null ? active.ctx.getTraceId() : row.getTraceId());
                meta.put("checkpointKey", active.checkpointKey);
                meta.put("resumed", true);
                meta.put("replayFromSeq", lastSeq);
                ServerSentEvent<Object> metaEvent = ServerSentEvent.builder().event("meta").data(meta).build();
                ServerSentEvent<Object> resumeEvent = ServerSentEvent.builder().event("resume")
                        .data(Map.of("checkpointKey", active.checkpointKey,
                                "mode", "LIVE_RECONNECT", "lastSeq", lastSeq))
                        .build();

                boolean replayTerminal = !replay.isEmpty() && isTerminalEvent(replay.get(replay.size() - 1));
                if (replayTerminal) {
                    active.tails.remove(tailSink);
                    tailSink.tryEmitComplete();
                    return Flux.concat(Flux.just(metaEvent, resumeEvent), Flux.fromIterable(replay));
                }

                Flux<ServerSentEvent<Object>> tail = tailSink.asFlux()
                        .filter(ev -> seqOf(ev) > cursor.get())
                        .doOnNext(ev -> cursor.set(seqOf(ev)))
                        .takeUntil(ChatService::isTerminalEvent);

                return Flux.concat(Flux.just(metaEvent, resumeEvent), Flux.fromIterable(replay), tail)
                        .doFinally(sig -> {
                            active.tails.remove(tailSink);
                            tailSink.tryEmitComplete();
                            if (sig == SignalType.CANCEL && !active.finalized.get() && active.detached.get()) {
                                scheduleDisconnectGrace(active);
                            }
                        });
            } catch (Exception e) {
                active.tails.remove(tailSink);
                tailSink.tryEmitComplete();
                log.error("Live resume failed [key={}]: {}", active.checkpointKey, e.getMessage(), e);
                return Flux.just(buildErrorEvent(5001, "续流恢复失败，请稍后重试"));
            }
        });
    }

    private Flux<ServerSentEvent<Object>> buildReplayOnlyResume(AiCheckpointStream row, Long userId, int lastSeq) {
        try {
            AtomicInteger cursor = new AtomicInteger(lastSeq);
            List<ServerSentEvent<Object>> replay = loadReplayEvents(row.getCheckpointKey(), userId, lastSeq, cursor);
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("sessionId", row.getSessionId());
            meta.put("agentId", row.getAgentId());
            meta.put("traceId", row.getTraceId());
            meta.put("checkpointKey", row.getCheckpointKey());
            meta.put("resumed", true);
            meta.put("replayFromSeq", lastSeq);
            meta.put("replayOnly", true);
            ServerSentEvent<Object> metaEvent = ServerSentEvent.builder().event("meta").data(meta).build();
            return Flux.concat(Flux.just(metaEvent), Flux.fromIterable(replay));
        } catch (Exception e) {
            log.error("Replay resume failed [key={}]: {}", row.getCheckpointKey(), e.getMessage(), e);
            return Flux.just(buildErrorEvent(5001, "续流恢复失败，请稍后重试"));
        }
    }

    private List<ServerSentEvent<Object>> loadReplayEvents(String checkpointKey, Long userId,
                                                            int afterSeq, AtomicInteger cursor) {
        List<ServerSentEvent<Object>> out = new ArrayList<>();
        int after = Math.max(0, afterSeq);
        for (int guard = 0; guard < 40; guard++) {
            List<AiCheckpointEvent> page = checkpointStreamService.listEvents(checkpointKey, userId, after, 500);
            if (page == null || page.isEmpty()) {
                break;
            }
            for (AiCheckpointEvent ev : page) {
                ServerSentEvent<Object> sse = toServerSentEvent(ev);
                out.add(sse);
                int seq = seqOf(sse);
                if (seq > cursor.get()) {
                    cursor.set(seq);
                }
                if (isTerminalEvent(sse)) {
                    return out;
                }
                after = seq;
            }
            if (page.size() < 500) {
                break;
            }
        }
        return out;
    }

    private ServerSentEvent<Object> toServerSentEvent(AiCheckpointEvent ev) {
        Object data;
        String json = ev.getPayloadJson();
        if (json == null || json.isBlank()) {
            data = Map.of();
        } else {
            try {
                data = objectMapper.readValue(json, Object.class);
            } catch (Exception e) {
                data = json;
            }
        }
        ServerSentEvent.Builder<Object> builder = ServerSentEvent.builder().event(ev.getEvent()).data(data);
        if (ev.getSeq() != null) {
            builder.id(String.valueOf(ev.getSeq()));
        }
        return builder.build();
    }

    private static int seqOf(ServerSentEvent<Object> ev) {
        if (ev == null || ev.id() == null) return -1;
        try {
            return Integer.parseInt(ev.id());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static boolean isTerminalEvent(ServerSentEvent<Object> ev) {
        if (ev == null || ev.event() == null) return false;
        return "done".equals(ev.event()) || "error".equals(ev.event());
    }

    private void persistPartialMessage(ActiveStream active) {
        try {
            if (active.fullText.length() == 0 && active.ctx.getToolCalls().isEmpty()) {
                return;
            }
            long latency = System.currentTimeMillis() - active.startMs;
            AiMessage saved = historyService.appendAssistantMessage(active.userId, active.sessionId,
                    active.fullText.toString(),
                    toJsonSafe(active.ctx.getToolCalls()), toJsonSafe(active.ctx.getCitations()),
                    active.promptTokens.get(), active.completionTokens.get(), latency);
            if (saved != null) {
                toolLogService.backfillMessageId(active.userId, active.sessionId, active.ctx.getTraceId(), saved.getId());
                safeUpdateAssistantMessageId(active.checkpointKey, saved.getId());
            }
        } catch (Exception e) {
            log.warn("Failed to persist partial assistant message [key={}]: {}", active.checkpointKey, e.getMessage());
        }
    }

    private void finishActiveStream(ActiveStream active, String state, String error) {
        if (checkpointStreamService == null || active == null) {
            return;
        }
        try {
            checkpointStreamService.finishStream(active.checkpointKey, state, error);
        } catch (Exception e) {
            log.warn("Failed to finish stream checkpoint [key={}, state={}]: {}",
                    active.checkpointKey, state, e.getMessage());
        }
    }

    private void safeUpdateAssistantMessageId(String checkpointKey, Long messageId) {
        if (checkpointStreamService == null || checkpointKey == null || messageId == null) {
            return;
        }
        try {
            checkpointStreamService.updateAssistantMessageId(checkpointKey, messageId);
        } catch (Exception e) {
            log.warn("Failed to link assistant message [key={}, messageId={}]: {}", checkpointKey, messageId, e.getMessage());
        }
    }

    private void completeActive(ActiveStream active) {
        if (active == null) {
            return;
        }
        liveStreams.remove(active.checkpointKey, active);
        synchronized (active.lock) {
            Disposable timer = active.graceTimer;
            if (timer != null && !timer.isDisposed()) {
                timer.dispose();
            }
            active.graceTimer = null;
            for (Sinks.Many<ServerSentEvent<Object>> tail : active.tails) {
                tail.tryEmitComplete();
            }
            active.tails.clear();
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
