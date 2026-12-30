package com.agent.platform.controller;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.service.QdrantClientService;
import com.agent.platform.service.QwenEmbeddingService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/**
 * Built-in standard MCP (Model Context Protocol) Streamable HTTP JSON-RPC 2.0 server.
 * Allows out-of-the-box demonstration of MCP `tools/list` discovery and `tools/call` execution
 * without requiring an external third-party MCP server.
 *
 * <p>授权模型（纵深防御）：
 * <ul>
 *   <li>该端点在 {@code SecurityConfig} 中被 `permitAll`（不要求 JWT），因此鉴权完全由本控制器自身完成；</li>
 *   <li>仅接受本机回环地址（loopback）发起的调用；拒绝携带代理转发头的请求，避免反向代理改写来源后绕过回环判断；</li>
 *   <li>若配置了内部共享令牌（`app.mcp.builtin.token`，环境变量 `MCP_BUILTIN_TOKEN`），则额外要求请求头
 *   `X-Internal-Token`（或 `Authorization: Bearer <token>`）常量时间匹配；未配置令牌时该检查关闭，
 *   供本服务内部 `McpClientService` 回环自调用，不附带任何凭证。</li>
 * </ul>
 * 暴露的工具仅为只读聚合统计（运行摘要、知识库资产清单），不提供任意 SQL 查询或沙箱代码执行能力。
 */
@Slf4j
@RestController
@RequestMapping("/api/mcp-builtin")
public class BuiltinMcpController {

    /** 可选内部共享令牌；空字符串表示关闭令牌校验，仅保留回环限制。 */
    @Value("${app.mcp.builtin.token:}")
    private String internalToken;

    private static final List<String> FORWARDING_HEADERS = List.of(
            "X-Forwarded-For", "X-Real-IP", "X-Forwarded-Host", "Forwarded");

    private final JdbcTemplate jdbcTemplate;
    private final QdrantClientService qdrantClient;
    private final QwenEmbeddingService embeddingService;

    public BuiltinMcpController(JdbcTemplate jdbcTemplate,
                                QdrantClientService qdrantClient,
                                QwenEmbeddingService embeddingService) {
        this.jdbcTemplate = jdbcTemplate;
        this.qdrantClient = qdrantClient;
        this.embeddingService = embeddingService;
    }

    @PostMapping("/rpc")
    public Map<String, Object> handleRpc(@RequestBody Map<String, Object> req, HttpServletRequest httpRequest) {
        authorize(httpRequest);

        Object id = req.get("id");
        String method = String.valueOf(req.getOrDefault("method", ""));
        @SuppressWarnings("unchecked")
        Map<String, Object> params = (Map<String, Object>) req.getOrDefault("params", Map.of());

        Object result = switch (method) {
            case "initialize" -> Map.of(
                    "protocolVersion", "2024-11-05",
                    "capabilities", Map.of("tools", Map.of()),
                    "serverInfo", Map.of("name", "agent-platform-ops-mcp", "version", "2.8.0")
            );
            case "tools/list" -> Map.of("tools", List.of(
                    Map.of(
                            "name", "platform_ops_summary",
                            "description", "查询当前 Agent Platform 的实时运行统计（会话总数、文档总数、工具调用次数、Qdrant 状态与千问向量模型配置）",
                            "inputSchema", Map.of("type", "object", "properties", Map.of())
                    ),
                    Map.of(
                            "name", "kb_inventory_report",
                            "description", "输出平台内所有知识库的文档数量与切片统计清单",
                            "inputSchema", Map.of("type", "object", "properties", Map.of())
                    )
            ));
            case "tools/call" -> handleToolCall(params);
            default -> Map.of("ok", true);
        };

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("jsonrpc", "2.0");
        resp.put("id", id);
        resp.put("result", result);
        return resp;
    }

    /** 回环 + 转发头 + 可选内部令牌校验。任一不满足即抛 403。 */
    private void authorize(HttpServletRequest httpRequest) {
        String remoteAddr = httpRequest == null ? "" : httpRequest.getRemoteAddr();
        if (!isLoopback(remoteAddr)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "内置运维 MCP 仅允许本机回环调用");
        }
        if (hasForwardingHeader(httpRequest)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "内置运维 MCP 不接受代理转发请求");
        }
        if (internalToken != null && !internalToken.isBlank()) {
            String presented = resolvePresentedToken(httpRequest);
            if (!constantTimeEquals(internalToken, presented)) {
                throw new BusinessException(ErrorCode.FORBIDDEN, "内置运维 MCP 凭证无效");
            }
        }
    }

    private static boolean hasForwardingHeader(HttpServletRequest httpRequest) {
        if (httpRequest == null) return false;
        for (String header : FORWARDING_HEADERS) {
            if (httpRequest.getHeader(header) != null && !httpRequest.getHeader(header).isBlank()) {
                return true;
            }
        }
        return false;
    }

    private static String resolvePresentedToken(HttpServletRequest httpRequest) {
        if (httpRequest == null) return null;
        String token = httpRequest.getHeader("X-Internal-Token");
        if (token != null && !token.isBlank()) return token.trim();
        String authorization = httpRequest.getHeader("Authorization");
        if (authorization != null && authorization.startsWith("Bearer ")) {
            return authorization.substring(7).trim();
        }
        return null;
    }

    private static boolean constantTimeEquals(String expected, String presented) {
        if (presented == null) return false;
        byte[] expectedBytes = expected.getBytes(StandardCharsets.UTF_8);
        byte[] presentedBytes = presented.getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(expectedBytes, presentedBytes);
    }

    private Map<String, Object> handleToolCall(Map<String, Object> params) {
        String name = String.valueOf(params.getOrDefault("name", ""));
        String text = switch (name) {
            case "platform_ops_summary" -> buildOpsSummary();
            case "kb_inventory_report" -> buildKbReport();
            default -> "未知内置 MCP 工具: " + name;
        };
        return Map.of("content", List.of(Map.of("type", "text", "text", text)));
    }

    private String buildOpsSummary() {
        Long sessions = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM ai_session", Long.class);
        Long docs = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM ai_document", Long.class);
        Long chunks = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM ai_chunk", Long.class);
        Long toolCalls = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM ai_tool_log", Long.class);
        return String.format(
                "Agent Platform 实时运维摘要:\n- 累计会话: %d\n- 知识库文档: %d 篇（%d 个向量切片）\n- 工具调用审计: %d 次\n- 向量模型: %s (%d 维)\n- Qdrant 状态: %s",
                sessions, docs, chunks, toolCalls,
                embeddingService.getModel(), embeddingService.getDimensions(),
                qdrantClient.isHealthy() ? "HEALTHY" : "DEGRADED");
    }

    private String buildKbReport() {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT kb.id, kb.name, kb.doc_count, COUNT(c.id) AS total_chunks " +
                        "FROM ai_knowledge_base kb LEFT JOIN ai_chunk c ON kb.id = c.kb_id " +
                        "GROUP BY kb.id, kb.name, kb.doc_count ORDER BY kb.id ASC LIMIT 20");
        if (rows.isEmpty()) return "当前暂无知识库。";
        StringBuilder sb = new StringBuilder("知识库资产清单:\n");
        for (Map<String, Object> r : rows) {
            sb.append(String.format("- [KB #%s] %s：文档 %s 篇，切片 %s 个\n",
                    r.get("id"), r.get("name"), r.get("doc_count"), r.get("total_chunks")));
        }
        return sb.toString().trim();
    }

    /**
     * Loopback check that covers IPv4 (`127.0.0.1`), IPv6 (`::1`), and IPv4-mapped IPv6
     * (`::ffff:127.0.0.1`) instead of relying on brittle string equality.
     */
    private static boolean isLoopback(String addr) {
        if (addr == null || addr.isBlank()) return false;
        try {
            InetAddress inet = InetAddress.getByName(addr);
            if (inet.isLoopbackAddress()) return true;
            byte[] b = inet.getAddress();
            if (b.length == 16 && b[10] == (byte) 0xFF && b[11] == (byte) 0xFF) {
                return b[12] == 127;
            }
            return false;
        } catch (UnknownHostException e) {
            return false;
        }
    }
}
