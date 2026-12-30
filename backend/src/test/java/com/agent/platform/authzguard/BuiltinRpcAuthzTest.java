package com.agent.platform.authzguard;

import com.agent.platform.common.GlobalExceptionHandler;
import com.agent.platform.controller.BuiltinMcpController;
import com.agent.platform.service.QdrantClientService;
import com.agent.platform.service.QwenEmbeddingService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 授权守卫测试：`/api/mcp-builtin/rpc` 在 SecurityConfig 中被 permitAll，不要求 JWT，鉴权完全由控制器自身完成。
 * 这些用例锁定如下契约：
 * <ul>
 *   <li>非回环地址的匿名请求一律 403，且不得触碰数据库 / 内部服务；</li>
 *   <li>携带代理转发头（X-Forwarded-For / X-Real-IP / ...）的请求 403，避免代理改写来源绕过回环判断；</li>
 *   <li>未配置内部令牌时，仅保留回环限制（内部 McpClientService 回环自调用不附带凭证）；</li>
 *   <li>配置内部令牌后，缺少/错误令牌 403，常量时间匹配通过才放行；</li>
 *   <li>暴露工具仅为只读聚合统计，未知工具名不得触发任何后端执行。</li>
 * </ul>
 */
class BuiltinRpcAuthzTest {

    private JdbcTemplate jdbcTemplate;
    private QdrantClientService qdrantClient;
    private QwenEmbeddingService embeddingService;
    private BuiltinMcpController controller;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        jdbcTemplate = mock(JdbcTemplate.class);
        qdrantClient = mock(QdrantClientService.class);
        embeddingService = mock(QwenEmbeddingService.class);
        controller = new BuiltinMcpController(jdbcTemplate, qdrantClient, embeddingService);
        ReflectionTestUtils.setField(controller, "internalToken", "");
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    private static final String LIST_BODY = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}";

    @Test
    void nonLoopbackAnonymousRejectedWith403WithoutTouchingDb() throws Exception {
        mvc.perform(post("/api/mcp-builtin/rpc")
                        .contentType("application/json")
                        .content(LIST_BODY)
                        .with(req -> { req.setRemoteAddr("203.0.113.10"); return req; }))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(403));
        verifyNoInteractions(jdbcTemplate, qdrantClient, embeddingService);
    }

    @Test
    void nonLoopbackRejectsEvenWithForgedForwardedHeaders() throws Exception {
        mvc.perform(post("/api/mcp-builtin/rpc")
                        .contentType("application/json")
                        .content(LIST_BODY)
                        .with(req -> {
                            req.setRemoteAddr("172.18.0.5");
                            req.addHeader("X-Forwarded-For", "127.0.0.1");
                            req.addHeader("X-Real-IP", "127.0.0.1");
                            return req;
                        }))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(403));
        verifyNoInteractions(jdbcTemplate);
    }

    @Test
    void loopbackRequestAcceptedWhenTokenDisabled() throws Exception {
        mvc.perform(post("/api/mcp-builtin/rpc")
                        .contentType("application/json")
                        .content(LIST_BODY)
                        .with(req -> { req.setRemoteAddr("127.0.0.1"); return req; }))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.jsonrpc").value("2.0"))
                .andExpect(jsonPath("$.result.tools").isArray())
                .andExpect(jsonPath("$.result.tools.length()").value(2));
    }

    @Test
    void loopbackRejectsForwardingHeaders() throws Exception {
        mvc.perform(post("/api/mcp-builtin/rpc")
                        .contentType("application/json")
                        .content(LIST_BODY)
                        .with(req -> {
                            req.setRemoteAddr("127.0.0.1");
                            req.addHeader("X-Forwarded-For", "203.0.113.10");
                            return req;
                        }))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(403));
    }

    @Test
    void configuredTokenMissingHeaderRejected() throws Exception {
        ReflectionTestUtils.setField(controller, "internalToken", "shared-secret-xyz");
        mvc.perform(post("/api/mcp-builtin/rpc")
                        .contentType("application/json")
                        .content(LIST_BODY)
                        .with(req -> { req.setRemoteAddr("127.0.0.1"); return req; }))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(403));
    }

    @Test
    void configuredTokenWrongBearerRejected() throws Exception {
        ReflectionTestUtils.setField(controller, "internalToken", "shared-secret-xyz");
        mvc.perform(post("/api/mcp-builtin/rpc")
                        .contentType("application/json")
                        .content(LIST_BODY)
                        .with(req -> {
                            req.setRemoteAddr("127.0.0.1");
                            req.addHeader("Authorization", "Bearer wrong-token");
                            return req;
                        }))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(403));
    }

    @Test
    void configuredTokenValidInternalHeaderAccepted() throws Exception {
        ReflectionTestUtils.setField(controller, "internalToken", "shared-secret-xyz");
        mvc.perform(post("/api/mcp-builtin/rpc")
                        .contentType("application/json")
                        .content(LIST_BODY)
                        .with(req -> {
                            req.setRemoteAddr("127.0.0.1");
                            req.addHeader("X-Internal-Token", "shared-secret-xyz");
                            return req;
                        }))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.tools.length()").value(2));
    }

    @Test
    void unknownToolNameDoesNotTriggerBackendExecution() throws Exception {
        // 未知工具名（包括伪装成 SQL / 沙箱的名字）仅返回提示文本，不触碰数据库。
        String unknown = "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"executeReadOnlySql\",\"arguments\":{}}}";
        mvc.perform(post("/api/mcp-builtin/rpc")
                        .contentType("application/json")
                        .content(unknown)
                        .with(req -> { req.setRemoteAddr("127.0.0.1"); return req; }))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.content[0].text").value(org.hamcrest.Matchers.containsString("未知内置 MCP 工具")));
        verifyNoInteractions(jdbcTemplate);
    }
}
