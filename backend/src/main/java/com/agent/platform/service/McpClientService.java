package com.agent.platform.service;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.CryptoUtil;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.common.McpHeaderGuard;
import com.agent.platform.common.SafeUrlValidator;
import com.agent.platform.entity.AiMcpServer;
import com.agent.platform.mapper.McpServerMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/**
 * Lightweight MCP (Model Context Protocol) Client supporting both:
 *   1. Streamable HTTP JSON-RPC endpoints (POST JSON-RPC directly)
 *   2. Classic MCP SSE endpoints (GET SSE -> receive `endpoint` -> POST JSON-RPC -> receive `message` event)
 *
 * Security / resource guards:
 *   - Resolved SSE endpoint is re-validated by SafeUrlValidator and constrained to the same origin
 *     (host + no scheme downgrade), preventing a malicious MCP server from redirecting later RPCs
 *     to an internal / link-local address.
 *   - SSE sessions are cached per serverId with an idle/eviction cap; the reader thread and response
 *     body are reliably closed on failure or eviction.
 */
@Slf4j
@Service
public class McpClientService {

    private static final Set<String> SUPPORTED_TRANSPORTS = Set.of("SSE", "STREAMABLE_HTTP");

    /** Plaintext headers JSON ceiling before encryption; the TEXT column (65535 B) leaves headroom for Base64/IV growth. */
    private static final int MAX_HEADERS_PLAINTEXT_BYTES = 32 * 1024;

    /** Fallback crypto secret matching {@code CryptoUtil}'s {@code @Value} default; replaced by the Spring-injected bean when available. */
    private static final String DEFAULT_CRYPTO_SECRET = "AgentPlatformAes256SecretKey2026";

    private final McpServerMapper mcpServerMapper;
    private final ObjectMapper objectMapper;

    /**
     * AES-256-GCM cipher for headers at rest. Field-level default keeps legacy {@code new McpClientService(...)}
     * test construction working without a Spring context; the optional setter lets Spring inject the configured bean.
     */
    private CryptoUtil cryptoUtil = new CryptoUtil(DEFAULT_CRYPTO_SECRET);

    /** Max pooled SSE sessions (global bounded pool). Beyond this cap the LRU session is evicted. */
    private final int maxSessions;
    /** Idle session TTL in milliseconds; expired sessions are closed and removed. */
    private final long idleTimeoutMs;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    /**
     * Reusable SSE sessions keyed by composite {@code userId:serverId}. The userId dimension keeps
     * private server configurations strictly per-tenant: even if ids were ever reused, sessions are
     * never shared across users.
     */
    private final ConcurrentHashMap<String, SseSession> sseSessions = new ConcurrentHashMap<>();

    /** Backward-compatible constructor used by existing unit tests; applies safe defaults. */
    public McpClientService(McpServerMapper mcpServerMapper, ObjectMapper objectMapper) {
        this(mcpServerMapper, objectMapper, 64, 300_000L);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public McpClientService(McpServerMapper mcpServerMapper,
                            ObjectMapper objectMapper,
                            @Value("${app.mcp.pool.max-sessions:64}") int maxSessions,
                            @Value("${app.mcp.pool.idle-timeout-seconds:300}") long idleTimeoutSeconds) {
        this.mcpServerMapper = mcpServerMapper;
        this.objectMapper = objectMapper;
        this.maxSessions = Math.max(1, maxSessions);
        this.idleTimeoutMs = Math.max(100L, idleTimeoutSeconds * 1_000L);
    }

    /** Optional Spring override; legacy direct construction leaves the default-key cipher in place. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setCryptoUtil(CryptoUtil cryptoUtil) {
        if (cryptoUtil != null) {
            this.cryptoUtil = cryptoUtil;
        }
    }

    public List<McpServerVO> listForUser(Long userId) {
        return mcpServerMapper.selectList(
                Wrappers.<AiMcpServer>lambdaQuery()
                        .eq(AiMcpServer::getUserId, userId)
                        .orderByDesc(AiMcpServer::getId))
                .stream().map(this::toVO).toList();
    }

    public McpServerVO create(Long userId, SaveMcpReq req) {
        AiMcpServer s = new AiMcpServer();
        s.setUserId(userId);
        applyFields(s, req);
        s.setHeadersJson(encryptHeaderMap(req.getHeaders()));
        s.setLastSyncStatus("UNCHECKED");
        mcpServerMapper.insert(s);
        return toVO(s);
    }

    public McpServerVO update(Long userId, Long id, SaveMcpReq req) {
        AiMcpServer s = requireOwned(userId, id);
        invalidateSession(s);
        // Decrypt the stored plaintext headers first, then run the mask/keep-original merge against the real secrets,
        // and re-encrypt the merged result. A submitted mask (`******`) or absent header keeps the stored original.
        Map<String, String> stored = decryptHeaderMap(s.getHeadersJson());
        Map<String, String> merged = McpHeaderGuard.mergeForUpdate(req.getHeaders(), stored);
        applyFields(s, req);
        s.setHeadersJson(encryptHeaderMap(merged));
        mcpServerMapper.updateById(s);
        return toVO(s);
    }

    public void delete(Long userId, Long id) {
        AiMcpServer s = requireOwned(userId, id);
        invalidateSession(s);
        mcpServerMapper.deleteById(s.getId());
    }

    /**
     * Connects to the MCP server, initializes session, discovers tools via `tools/list`,
     * and persists the cached tool metadata.
     */
    public McpServerVO syncTools(Long userId, Long id) {
        AiMcpServer server = requireOwned(userId, id);
        try {
            List<McpToolMeta> tools = discoverTools(server);
            server.setToolsCacheJson(objectMapper.writeValueAsString(tools));
            server.setLastSyncStatus("OK");
            server.setLastSyncError(null);
            mcpServerMapper.updateById(server);
            log.info("MCP server [{}] synced {} tools", server.getName(), tools.size());
        } catch (Exception e) {
            server.setLastSyncStatus("FAILED");
            server.setLastSyncError(truncate(e.getMessage(), 480));
            mcpServerMapper.updateById(server);
            throw new BusinessException(ErrorCode.MCP_ERROR, "MCP 工具发现失败: " + e.getMessage());
        }
        return toVO(server);
    }

    /**
     * Builds Spring AI ToolCallbacks for all enabled MCP servers bound to an Agent.
     */
    public List<ToolCallback> buildToolCallbacks(Long userId, List<Long> mcpServerIds) {
        if (mcpServerIds == null || mcpServerIds.isEmpty()) {
            return List.of();
        }
        List<AiMcpServer> servers = mcpServerMapper.selectList(
                Wrappers.<AiMcpServer>lambdaQuery()
                        .eq(AiMcpServer::getUserId, userId)
                        .eq(AiMcpServer::getEnabled, 1)
                        .in(AiMcpServer::getId, mcpServerIds));

        List<ToolCallback> callbacks = new ArrayList<>();
        for (AiMcpServer server : servers) {
            List<McpToolMeta> tools = parseToolsCache(server.getToolsCacheJson());
            if (tools.isEmpty()) {
                try {
                    tools = discoverTools(server);
                    server.setToolsCacheJson(objectMapper.writeValueAsString(tools));
                    server.setLastSyncStatus("OK");
                    mcpServerMapper.updateById(server);
                } catch (Exception e) {
                    log.warn("Auto-discovery failed for MCP server {}: {}", server.getName(), e.getMessage());
                    continue;
                }
            }
            for (McpToolMeta tool : tools) {
                callbacks.add(createMcpCallback(server, tool));
            }
        }
        return callbacks;
    }

    private ToolCallback createMcpCallback(AiMcpServer server, McpToolMeta tool) {
        String safeSchema = (tool.getInputSchema() == null || tool.getInputSchema().isBlank())
                ? "{\"type\":\"object\",\"properties\":{}}" : tool.getInputSchema();
        ToolDefinition definition = DefaultToolDefinition.builder()
                .name("mcp_" + server.getId() + "_" + tool.getName())
                .description("[MCP:" + server.getName() + "] " + (tool.getDescription() == null ? tool.getName() : tool.getDescription()))
                .inputSchema(safeSchema)
                .build();

        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return definition;
            }

            @Override
            public String call(String toolInput) {
                return invokeRemoteTool(server, tool.getName(), toolInput);
            }
        };
    }

    private List<McpToolMeta> discoverTools(AiMcpServer server) throws Exception {
        SafeUrlValidator.validateMcpEndpoint(server.getEndpointUrl());
        Map<String, String> headers = parseHeaders(server.getHeadersJson());
        JsonNode listResult = "STREAMABLE_HTTP".equals(server.getTransportType())
                ? executeStreamableHttp(server.getEndpointUrl(), headers, "tools/list", Map.of())
                : executeSseRpc(server, headers, "tools/list", Map.of());

        List<McpToolMeta> tools = new ArrayList<>();
        JsonNode arr = listResult.path("tools");
        if (arr.isArray()) {
            for (JsonNode n : arr) {
                String schema = n.has("inputSchema") ? objectMapper.writeValueAsString(n.get("inputSchema"))
                        : "{\"type\":\"object\",\"properties\":{}}";
                tools.add(new McpToolMeta(
                        n.path("name").asText(),
                        n.path("description").asText(""),
                        schema
                ));
            }
        }
        return tools;
    }

    private String invokeRemoteTool(AiMcpServer server, String remoteToolName, String toolInputJson) {
        try {
            SafeUrlValidator.validateMcpEndpoint(server.getEndpointUrl());
            Map<String, Object> args = (toolInputJson == null || toolInputJson.isBlank())
                    ? Map.of()
                    : objectMapper.readValue(toolInputJson, new TypeReference<>() {});
            Map<String, String> headers = parseHeaders(server.getHeadersJson());
            Map<String, Object> params = Map.of("name", remoteToolName, "arguments", args);

            JsonNode result = "STREAMABLE_HTTP".equals(server.getTransportType())
                    ? executeStreamableHttp(server.getEndpointUrl(), headers, "tools/call", params)
                    : executeSseRpc(server, headers, "tools/call", params);

            JsonNode content = result.path("content");
            if (content.isArray()) {
                StringBuilder sb = new StringBuilder();
                for (JsonNode item : content) {
                    if (item.has("text")) {
                        if (!sb.isEmpty()) sb.append("\n");
                        sb.append(item.get("text").asText());
                    }
                }
                if (!sb.isEmpty()) return sb.toString();
            }
            return objectMapper.writeValueAsString(result);
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.MCP_ERROR, "调用 MCP 工具 " + remoteToolName + " 失败: " + e.getMessage(), e);
        }
    }

    /**
     * Streamable HTTP MCP transport (direct JSON-RPC POST).
     */
    private JsonNode executeStreamableHttp(String url, Map<String, String> headers,
                                           String method, Map<String, Object> params) throws Exception {
        Map<String, Object> rpc = Map.of(
                "jsonrpc", "2.0",
                "id", UUID.randomUUID().toString(),
                "method", method,
                "params", params
        );
        HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(rpc), StandardCharsets.UTF_8));
        headers.forEach(reqBuilder::header);

        HttpResponse<String> resp = httpClient.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IllegalStateException("HTTP " + resp.statusCode() + ": " + truncate(resp.body(), 200));
        }
        String body = resp.body().trim();
        if (body.startsWith("event:") || body.startsWith("data:")) {
            for (String line : body.split("\n")) {
                if (line.startsWith("data:")) {
                    JsonNode node = objectMapper.readTree(line.substring(5).trim());
                    if (node.has("result")) return node.get("result");
                    if (node.has("error")) throw new IllegalStateException(node.get("error").toString());
                }
            }
        }
        JsonNode root = objectMapper.readTree(body);
        if (root.has("error")) {
            throw new IllegalStateException(root.get("error").toString());
        }
        return root.path("result");
    }

    /**
     * Classic MCP SSE transport: reuse a cached SSE session; open one on first use.
     * The reader thread persists and dispatches replies by JSON-RPC id.
     */
    private JsonNode executeSseRpc(AiMcpServer server, Map<String, String> headers,
                                   String method, Map<String, Object> params) throws Exception {
        SseSession session = getOrCreateSseSession(server, headers);
        String reqId = UUID.randomUUID().toString();
        CompletableFuture<JsonNode> future = new CompletableFuture<>();
        session.pending.put(reqId, future);
        try {
            postJsonRpc(session.postEndpoint, headers, Map.of(
                    "jsonrpc", "2.0", "id", reqId, "method", method, "params", params));
            return future.get(15, TimeUnit.SECONDS);
        } catch (Exception e) {
            // Session is broken: evict and close it so the next call rebuilds a fresh one.
            invalidateSession(server);
            throw e;
        } finally {
            session.pending.remove(reqId);
        }
    }

    /** Composite pool key: tenant (userId) + server id, preventing cross-user session reuse. */
    String poolKey(AiMcpServer server) {
        Long uid = server.getUserId();
        return (uid == null ? "anon" : uid) + ":" + server.getId();
    }

    SseSession getOrCreateSseSession(AiMcpServer server, Map<String, String> headers) throws Exception {
        evictIdleSessions();
        String key = poolKey(server);
        SseSession cached = sseSessions.get(key);
        if (cached != null && !cached.closed) {
            cached.touch();
            return cached;
        }
        synchronized (sseSessions) {
            cached = sseSessions.get(key);
            if (cached != null && !cached.closed) {
                cached.touch();
                return cached;
            }
            trimToCap();
            SseSession fresh = openSseSession(server, headers);
            sseSessions.put(key, fresh);
            return fresh;
        }
    }

    /**
     * Opens the SSE transport and performs the initialize handshake. Protected so tests can supply
     * a stubbed session without any real network I/O.
     */
    protected SseSession openSseSession(AiMcpServer server, Map<String, String> headers) throws Exception {
        SseSession session = new SseSession(server.getId(), server.getEndpointUrl(), headers);
        HttpRequest.Builder sseReq = HttpRequest.newBuilder(URI.create(server.getEndpointUrl()))
                .timeout(Duration.ofSeconds(25))
                .header("Accept", "text/event-stream")
                .GET();
        headers.forEach(sseReq::header);

        HttpResponse<InputStream> resp = httpClient.send(sseReq.build(), HttpResponse.BodyHandlers.ofInputStream());
        if (resp.statusCode() != 200) {
            session.close();
            throw new IllegalStateException("SSE HTTP " + resp.statusCode());
        }
        session.response = resp;
        // Wrap the reader loop so any Throwable that escapes the loop's internal catch is logged
        // on the reader thread instead of being swallowed by the single-thread executor's future.
        session.executor.submit(() -> {
            try {
                sseReadLoop(session);
            } catch (Throwable t) {
                if (!session.closed) {
                    log.warn("MCP SSE reader loop failed for server {}: {}", server.getId(), t.getMessage());
                }
                throw t;
            }
        });

        if (!session.endpointReady.await(10, TimeUnit.SECONDS)) {
            session.close();
            throw new IllegalStateException("MCP SSE endpoint 事件等待超时");
        }
        if (session.postEndpoint == null) {
            session.close();
            throw new IllegalStateException("MCP SSE 未下发 endpoint 事件");
        }

        // MCP initialize handshake once per session
        postJsonRpc(session.postEndpoint, headers, Map.of(
                "jsonrpc", "2.0", "id", "init-" + server.getId(), "method", "initialize",
                "params", Map.of(
                        "protocolVersion", "2024-11-05",
                        "capabilities", Map.of(),
                        "clientInfo", Map.of("name", "agent-platform", "version", "2.8.0")
                )));
        postJsonRpc(session.postEndpoint, headers, Map.of("jsonrpc", "2.0", "method", "notifications/initialized"));
        return session;
    }

    private void sseReadLoop(SseSession session) {
        try (BufferedReader br = new BufferedReader(new InputStreamReader(session.response.body(), StandardCharsets.UTF_8))) {
            session.bufferedReader = br;
            String currentEvent = "message";
            String line;
            while ((line = br.readLine()) != null && !session.closed) {
                if (line.startsWith("event:")) {
                    currentEvent = line.substring(6).trim();
                } else if (line.startsWith("data:")) {
                    String data = line.substring(5).trim();
                    if ("endpoint".equals(currentEvent) && session.postEndpoint == null) {
                        session.postEndpoint = resolveRelativeUrl(session.sseUrl, data);
                        session.endpointReady.countDown();
                    } else if ("message".equals(currentEvent) && data.startsWith("{")) {
                        JsonNode msg = objectMapper.readTree(data);
                        String id = msg.path("id").asText();
                        CompletableFuture<JsonNode> fut = session.pending.remove(id);
                        if (fut != null) {
                            if (msg.has("error")) {
                                fut.completeExceptionally(new IllegalStateException(msg.get("error").toString()));
                            } else {
                                fut.complete(msg.path("result"));
                            }
                        }
                    }
                }
            }
        } catch (Exception e) {
            if (!session.closed) {
                session.pending.values().forEach(f -> f.completeExceptionally(e));
            }
        } finally {
            session.endpointReady.countDown();
        }
    }

    /** Closes and removes sessions idle beyond the configured TTL. Called lazily on borrow and by the sweeper. */
    void evictIdleSessions() {
        long now = System.currentTimeMillis();
        sseSessions.entrySet().removeIf(e -> {
            boolean idle = now - e.getValue().lastActive > idleTimeoutMs;
            if (idle) safeClose(e.getValue());
            return idle;
        });
    }

    /** LRU trim: when the pool exceeds {@link #maxSessions}, evict the least recently used sessions first. */
    private void trimToCap() {
        while (sseSessions.size() >= maxSessions) {
            Map.Entry<String, SseSession> oldest = sseSessions.entrySet().stream()
                    .min(Comparator.comparingLong(e -> e.getValue().lastActive))
                    .orElse(null);
            if (oldest == null) {
                break;
            }
            SseSession removed = sseSessions.remove(oldest.getKey());
            if (removed != null) {
                safeClose(removed);
            }
        }
    }

    /** Background sweeper: reclaim idle sessions so stale SSE connections do not pile up. */
    @Scheduled(fixedDelayString = "${app.mcp.pool.sweep-interval-seconds:60}000")
    public void sweepIdleSessions() {
        try {
            evictIdleSessions();
        } catch (Exception e) {
            log.warn("MCP idle session sweeper failed: {}", e.getMessage());
        }
    }

    /** Removes and closes the cached session for this server (composite tenant key). */
    void invalidateSession(AiMcpServer server) {
        SseSession session = sseSessions.remove(poolKey(server));
        if (session != null) {
            safeClose(session);
        }
    }

    /** Close a session without letting one failure suppress the rest of the pool shutdown. */
    private void safeClose(SseSession session) {
        try {
            session.close();
        } catch (Exception e) {
            log.warn("Failed to close MCP SSE session: {}", e.getMessage());
        }
    }

    /** Releases every pooled session on application shutdown. */
    @PreDestroy
    public void shutdownAll() {
        sseSessions.forEach((key, session) -> safeClose(session));
        sseSessions.clear();
    }

    /** Pool size snapshot for tests / diagnostics. */
    int poolSize() {
        return sseSessions.size();
    }

    boolean isSessionClosed(String key) {
        SseSession s = sseSessions.get(key);
        return s == null || s.isClosed();
    }

    private void postJsonRpc(String url, Map<String, String> headers, Map<String, Object> payload) throws Exception {
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(payload), StandardCharsets.UTF_8));
        headers.forEach(req::header);
        HttpResponse<String> resp = httpClient.send(req.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IllegalStateException("MCP POST failed HTTP " + resp.statusCode());
        }
    }

    /**
     * Resolve a possibly-relative SSE endpoint event URL against the base URL, then re-run the
     * outbound URL validator and enforce same-origin policy (host match; https cannot downgrade to http).
     */
    String resolveRelativeUrl(String baseUrl, String path) {
        URI base = URI.create(baseUrl);
        URI resolved = base.resolve(path);
        String abs = resolved.toString();
        SafeUrlValidator.validateMcpEndpoint(abs);
        requireSameOrigin(base, resolved);
        return abs;
    }

    private static void requireSameOrigin(URI base, URI resolved) {
        String bHost = base.getHost() == null ? "" : base.getHost().toLowerCase();
        String rHost = resolved.getHost() == null ? "" : resolved.getHost().toLowerCase();
        if (bHost.isEmpty() || !bHost.equals(rHost)) {
            throw new BusinessException(ErrorCode.MCP_ERROR, "MCP endpoint 跳转到非同源地址: " + resolved);
        }
        String bScheme = base.getScheme();
        String rScheme = resolved.getScheme();
        if (bScheme != null && "https".equalsIgnoreCase(bScheme) && rScheme != null && !"https".equalsIgnoreCase(rScheme)) {
            throw new BusinessException(ErrorCode.MCP_ERROR, "MCP endpoint 协议降级被拦截: " + resolved);
        }
    }

    private AiMcpServer requireOwned(Long userId, Long id) {
        AiMcpServer s = mcpServerMapper.selectById(id);
        if (s == null) throw new BusinessException(ErrorCode.NOT_FOUND, "MCP Server 不存在");
        if (!s.getUserId().equals(userId)) throw new BusinessException(ErrorCode.FORBIDDEN, "无权操作该 MCP Server");
        return s;
    }

    private void applyFields(AiMcpServer s, SaveMcpReq req) {
        String cleanUrl = req.getEndpointUrl().trim();
        SafeUrlValidator.validateMcpEndpoint(cleanUrl);
        String transport = req.getTransportType() == null || req.getTransportType().isBlank()
                ? "SSE" : req.getTransportType().trim().toUpperCase();
        if (!SUPPORTED_TRANSPORTS.contains(transport)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "不支持的 MCP 传输类型: " + req.getTransportType());
        }
        s.setName(req.getName().trim());
        s.setDescription(req.getDescription() == null ? "" : req.getDescription().trim());
        s.setTransportType(transport);
        s.setEndpointUrl(cleanUrl);
        s.setEnabled(req.getEnabled() == null ? 1 : (req.getEnabled() ? 1 : 0));
    }

    /**
     * Decrypts the persisted headers envelope (legacy plaintext rows pass through transparently) and parses it
     * into the runtime header map. Used both for controller-facing VOs and for real outbound MCP calls.
     */
    private Map<String, String> parseHeaders(String stored) {
        String plain = decryptStoredHeaders(stored);
        if (plain == null || plain.isBlank()) return Map.of();
        try {
            return objectMapper.readValue(plain, new TypeReference<>() {});
        } catch (Exception e) {
            return Map.of();
        }
    }

    /** Decrypts a persisted headers JSON envelope; plaintext rows are returned unchanged for backward compatibility. */
    private String decryptStoredHeaders(String stored) {
        if (stored == null || stored.isBlank()) return "";
        try {
            return cryptoUtil.decrypt(stored);
        } catch (Exception e) {
            // Corrupt/undecryptable envelope: do not fall back to a plaintext write path; surface a generic business error.
            throw new BusinessException(ErrorCode.MCP_ERROR, "MCP 请求头存储数据损坏，请重新配置");
        }
    }

    /**
     * Decrypts a persisted {@code headersJson} column value (encrypted envelope or legacy plaintext JSON)
     * for pre-update mask merging in the controller. Never returns ciphertext or throws on missing input.
     */
    public Map<String, String> decryptHeadersForMerge(String storedHeadersJson) {
        return decryptHeaderMap(storedHeadersJson);
    }

    private Map<String, String> decryptHeaderMap(String stored) {
        return McpHeaderGuard.parseHeaders(decryptStoredHeaders(stored), objectMapper);
    }

    /** Serializes and encrypts the merged header map for persistence. Never degrades to plaintext on encrypt failure. */
    private String encryptHeaderMap(Map<String, String> headers) {
        Map<String, String> safe = headers == null ? Map.of() : headers;
        String json;
        try {
            json = objectMapper.writeValueAsString(safe);
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.MCP_ERROR, "MCP 请求头序列化失败");
        }
        if (json.getBytes(StandardCharsets.UTF_8).length > MAX_HEADERS_PLAINTEXT_BYTES) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "自定义请求头过大，请精简后再保存");
        }
        try {
            return cryptoUtil.encrypt(json);
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.MCP_ERROR, "MCP 请求头加密失败");
        }
    }

    private List<McpToolMeta> parseToolsCache(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private McpServerVO toVO(AiMcpServer s) {
        McpServerVO vo = new McpServerVO();
        vo.setId(s.getId());
        vo.setName(s.getName());
        vo.setDescription(s.getDescription());
        vo.setTransportType(s.getTransportType());
        vo.setEndpointUrl(s.getEndpointUrl());
        vo.setHeaders(parseHeaders(s.getHeadersJson()));
        vo.setEnabled(Integer.valueOf(1).equals(s.getEnabled()));
        vo.setLastSyncStatus(s.getLastSyncStatus());
        vo.setLastSyncError(s.getLastSyncError());
        vo.setTools(parseToolsCache(s.getToolsCacheJson()));
        return vo;
    }

    private String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }

    /** Reusable cached SSE session state (package-private for pool governance tests). */
    static final class SseSession {
        final Long serverId;
        final String sseUrl;
        final Map<String, String> headers;
        final ExecutorService executor;
        final ConcurrentHashMap<String, CompletableFuture<JsonNode>> pending = new ConcurrentHashMap<>();
        final CountDownLatch endpointReady = new CountDownLatch(1);
        volatile String postEndpoint;
        volatile boolean closed = false;
        volatile long lastActive = System.currentTimeMillis();
        HttpResponse<InputStream> response;
        BufferedReader bufferedReader;

        boolean isClosed() {
            return closed;
        }

        long lastActive() {
            return lastActive;
        }

        SseSession(Long serverId, String sseUrl, Map<String, String> headers) {
            this.serverId = serverId;
            this.sseUrl = sseUrl;
            this.headers = headers;
            this.executor = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "mcp-sse-" + serverId);
                t.setDaemon(true);
                return t;
            });
        }

        void touch() {
            lastActive = System.currentTimeMillis();
        }

        synchronized void close() {
            if (closed) return;
            closed = true;
            pending.values().forEach(f -> f.completeExceptionally(new IllegalStateException("MCP SSE 会话已关闭")));
            pending.clear();
            // Stop accepting new tasks and interrupt the reader thread; wait a bounded moment so
            // the thread exits instead of lingering after the session is evicted/closed.
            executor.shutdownNow();
            try {
                if (!executor.awaitTermination(1, TimeUnit.SECONDS)) {
                    // Reader still blocked on the stream; the response body close below unblocks it,
                    // and the thread is a daemon so it cannot block JVM shutdown.
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            try {
                if (bufferedReader != null) bufferedReader.close();
            } catch (Exception ignored) {
            }
            try {
                if (response != null && response.body() != null) response.body().close();
            } catch (Exception ignored) {
            }
        }
    }

    @Data
    public static class SaveMcpReq {
        @NotBlank(message = "MCP 服务名称不能为空")
        @Size(max = 100, message = "服务名称最长 100 字符")
        private String name;
        @Size(max = 255, message = "描述最长 255 字符")
        private String description;
        private String transportType;
        @NotBlank(message = "Endpoint URL 不能为空")
        @Size(max = 500, message = "Endpoint URL 最长 500 字符")
        private String endpointUrl;
        private Map<String, String> headers;
        private Boolean enabled;
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class McpToolMeta {
        private String name;
        private String description;
        private String inputSchema;
    }

    @Data
    public static class McpServerVO {
        private Long id;
        private String name;
        private String description;
        private String transportType;
        private String endpointUrl;
        private Map<String, String> headers;
        private boolean enabled;
        private String lastSyncStatus;
        private String lastSyncError;
        private List<McpToolMeta> tools;
    }
}
