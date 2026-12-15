package com.agent.platform.service;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.common.SafeUrlValidator;
import com.agent.platform.entity.AiMcpServer;
import com.agent.platform.mapper.McpServerMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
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
 * Discovers remote tools via `tools/list` and exposes them as Spring AI ToolCallback instances
 * so any configured Agent can invoke external MCP tools seamlessly inside the ReAct loop.
 */
@Slf4j
@Service
public class McpClientService {

    private final McpServerMapper mcpServerMapper;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    public McpClientService(McpServerMapper mcpServerMapper, ObjectMapper objectMapper) {
        this.mcpServerMapper = mcpServerMapper;
        this.objectMapper = objectMapper;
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
        s.setLastSyncStatus("UNCHECKED");
        mcpServerMapper.insert(s);
        return toVO(s);
    }

    public McpServerVO update(Long userId, Long id, SaveMcpReq req) {
        AiMcpServer s = requireOwned(userId, id);
        applyFields(s, req);
        mcpServerMapper.updateById(s);
        return toVO(s);
    }

    public void delete(Long userId, Long id) {
        AiMcpServer s = requireOwned(userId, id);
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
        JsonNode listResult = "STREAMABLE_HTTP".equalsIgnoreCase(server.getTransportType())
                ? executeStreamableHttp(server.getEndpointUrl(), headers, "tools/list", Map.of())
                : executeSseRpc(server.getEndpointUrl(), headers, "tools/list", Map.of());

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

            JsonNode result = "STREAMABLE_HTTP".equalsIgnoreCase(server.getTransportType())
                    ? executeStreamableHttp(server.getEndpointUrl(), headers, "tools/call", params)
                    : executeSseRpc(server.getEndpointUrl(), headers, "tools/call", params);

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
     * Classic MCP SSE transport: open SSE stream -> wait for `endpoint` -> send initialize + RPC -> await matching JSON-RPC id.
     */
    private JsonNode executeSseRpc(String sseUrl, Map<String, String> headers,
                                   String method, Map<String, Object> params) throws Exception {
        CompletableFuture<String> endpointFuture = new CompletableFuture<>();
        String reqId = UUID.randomUUID().toString();
        CompletableFuture<JsonNode> resultFuture = new CompletableFuture<>();

        HttpRequest.Builder sseReq = HttpRequest.newBuilder(URI.create(sseUrl))
                .timeout(Duration.ofSeconds(25))
                .header("Accept", "text/event-stream")
                .GET();
        headers.forEach(sseReq::header);

        ExecutorService readerPool = Executors.newSingleThreadExecutor();
        Future<?> readerTask = readerPool.submit(() -> {
            try {
                HttpResponse<java.io.InputStream> resp = httpClient.send(sseReq.build(), HttpResponse.BodyHandlers.ofInputStream());
                if (resp.statusCode() != 200) {
                    endpointFuture.completeExceptionally(new IllegalStateException("SSE HTTP " + resp.statusCode()));
                    return;
                }
                try (BufferedReader br = new BufferedReader(new InputStreamReader(resp.body(), StandardCharsets.UTF_8))) {
                    String currentEvent = "message";
                    String line;
                    while ((line = br.readLine()) != null && !resultFuture.isDone()) {
                        if (line.startsWith("event:")) {
                            currentEvent = line.substring(6).trim();
                        } else if (line.startsWith("data:")) {
                            String data = line.substring(5).trim();
                            if ("endpoint".equals(currentEvent) && !endpointFuture.isDone()) {
                                endpointFuture.complete(resolveRelativeUrl(sseUrl, data));
                            } else if ("message".equals(currentEvent) && data.startsWith("{")) {
                                JsonNode msg = objectMapper.readTree(data);
                                if (reqId.equals(msg.path("id").asText())) {
                                    if (msg.has("error")) {
                                        resultFuture.completeExceptionally(new IllegalStateException(msg.get("error").toString()));
                                    } else {
                                        resultFuture.complete(msg.path("result"));
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (Exception e) {
                if (!endpointFuture.isDone()) endpointFuture.completeExceptionally(e);
                if (!resultFuture.isDone()) resultFuture.completeExceptionally(e);
            }
        });

        try {
            String postEndpoint = endpointFuture.get(10, TimeUnit.SECONDS);
            // 1. initialize
            postJsonRpc(postEndpoint, headers, Map.of(
                    "jsonrpc", "2.0", "id", "init-1", "method", "initialize",
                    "params", Map.of(
                            "protocolVersion", "2024-11-05",
                            "capabilities", Map.of(),
                            "clientInfo", Map.of("name", "agent-platform", "version", "2.8.0")
                    )));
            // 2. notifications/initialized
            postJsonRpc(postEndpoint, headers, Map.of("jsonrpc", "2.0", "method", "notifications/initialized"));
            // 3. actual target RPC
            postJsonRpc(postEndpoint, headers, Map.of(
                    "jsonrpc", "2.0", "id", reqId, "method", method, "params", params));

            return resultFuture.get(15, TimeUnit.SECONDS);
        } finally {
            readerTask.cancel(true);
            readerPool.shutdownNow();
        }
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

    private String resolveRelativeUrl(String baseUrl, String path) {
        if (path.startsWith("http://") || path.startsWith("https://")) {
            return path;
        }
        return URI.create(baseUrl).resolve(path).toString();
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
        s.setName(req.getName().trim());
        s.setDescription(req.getDescription() == null ? "" : req.getDescription().trim());
        s.setTransportType(req.getTransportType() == null || req.getTransportType().isBlank()
                ? "SSE" : req.getTransportType().trim().toUpperCase());
        s.setEndpointUrl(cleanUrl);
        s.setEnabled(req.getEnabled() == null ? 1 : (req.getEnabled() ? 1 : 0));
        try {
            s.setHeadersJson(objectMapper.writeValueAsString(req.getHeaders() == null ? Map.of() : req.getHeaders()));
        } catch (Exception e) {
            s.setHeadersJson("{}");
        }
    }

    private Map<String, String> parseHeaders(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return Map.of();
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
