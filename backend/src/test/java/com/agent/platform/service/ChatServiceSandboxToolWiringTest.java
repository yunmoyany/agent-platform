package com.agent.platform.service;

import com.agent.platform.entity.AiAgent;
import com.agent.platform.mapper.CityMapper;
import com.agent.platform.service.sandbox.SandboxExecutionService;
import com.agent.platform.service.sandbox.SandboxRunResult;
import com.agent.platform.tool.AgentTools;
import com.agent.platform.tool.SandboxAgentTools;
import com.agent.platform.tool.ToolExecutionContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.publisher.Sinks;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ChatServiceSandboxToolWiringTest {

    private ChatService buildChatService(AgentTools agentTools, AgentService agentService) {
        ObjectMapper om = new ObjectMapper();
        org.mockito.Mockito.lenient().when(agentService.parseStringList(org.mockito.ArgumentMatchers.any())).thenAnswer(inv -> {
            String s = inv.getArgument(0);
            if (s == null || s.isBlank()) return List.of();
            try {
                return om.readValue(s, new com.fasterxml.jackson.core.type.TypeReference<List<String>>() { });
            } catch (Exception e) {
                return List.of();
            }
        });
        return new ChatService(
                agentService,
                mock(ModelProviderService.class),
                mock(DynamicChatModelFactory.class),
                mock(HistoryService.class),
                mock(KnowledgeBaseService.class),
                mock(McpClientService.class),
                mock(ToolLogService.class),
                mock(HitlApprovalService.class),
                agentTools,
                new ObjectMapper(),
                new SessionTurnLockRegistry());
    }

    private AgentTools realAgentTools() {
        return new AgentTools(mock(CityMapper.class), mock(JdbcTemplate.class),
                mock(TransactionTemplate.class), new ObjectMapper());
    }

    @SuppressWarnings("unchecked")
    private List<ToolCallback> invokeBuildTurnTools(ChatService cs, Long userId, AiAgent agent, ToolExecutionContext ctx)
            throws Exception {
        Method m = ChatService.class.getDeclaredMethod("buildTurnTools", Long.class, AiAgent.class, ToolExecutionContext.class);
        m.setAccessible(true);
        return (List<ToolCallback>) m.invoke(cs, userId, agent, ctx);
    }

    private ToolExecutionContext ctx(long userId) {
        Sinks.Many<ServerSentEvent<Object>> sink = Sinks.many().unicast().onBackpressureBuffer();
        sink.asFlux().subscribe(e -> { });
        return new ToolExecutionContext(userId, 900L, "trace-sbx-wiring", sink);
    }

    private AiAgent agentWithTools(String enabledJson, String approvalJson) {
        AiAgent a = new AiAgent();
        a.setId(1L);
        a.setEnabledToolsJson(enabledJson);
        a.setApprovalToolsJson(approvalJson);
        a.setKbIdsJson("[]");
        a.setMcpServerIdsJson("[]");
        return a;
    }

    private boolean requireApprovalFlag(ToolCallback cb) throws Exception {
        Field f = cb.getClass().getDeclaredField("requireApproval");
        f.setAccessible(true);
        return (boolean) f.get(cb);
    }

    @Test
    void sandboxToolIsOfferedOnlyWhenAgentEnablesItAndWrappedWithHitlApproval() throws Exception {
        SandboxExecutionService engine = mock(SandboxExecutionService.class);
        when(engine.runCode(eq(55L), eq("python"), eq("print(1+1)"), eq(5)))
                .thenReturn(new SandboxRunResult(true, "COMPLETED", 0, "2\n", "",
                        false, false, 12L, "执行完成"));

        ChatService cs = buildChatService(realAgentTools(), mock(AgentService.class));
        cs.setSandboxAgentTools(new SandboxAgentTools(engine));

        // Enabled + requires approval
        List<ToolCallback> enabled = invokeBuildTurnTools(cs, 55L,
                agentWithTools("[\"executeSandboxPython\",\"calculate\"]", "[\"executeSandboxPython\"]"), ctx(55L));
        Set<String> names = enabled.stream().map(c -> c.getToolDefinition().name()).collect(Collectors.toSet());
        assertTrue(names.contains("executeSandboxPython"));
        assertTrue(names.contains("calculate"));

        ToolCallback sandboxCb = enabled.stream()
                .filter(c -> "executeSandboxPython".equals(c.getToolDefinition().name()))
                .findFirst().orElseThrow();
        assertTrue(requireApprovalFlag(sandboxCb), "approvalTools containing executeSandboxPython must gate execution");

        // Direct callback invocation path (without HITL since requireApproval=false in next test) works and binds ctx userId
        List<ToolCallback> noApproval = invokeBuildTurnTools(cs, 55L,
                agentWithTools("[\"executeSandboxPython\"]", "[]"), ctx(55L));
        ToolCallback direct = noApproval.stream()
                .filter(c -> "executeSandboxPython".equals(c.getToolDefinition().name()))
                .findFirst().orElseThrow();
        assertFalse(requireApprovalFlag(direct));
        String out = direct.call("{\"code\":\"print(1+1)\",\"timeoutSeconds\":5}");
        // Spring AI DefaultToolCallResultConverter serializes String return values as JSON strings (\n -> \\n).
        assertTrue(out.contains("COMPLETED") && out.contains("2"), "Sandbox output should flow back through ObservableToolCallback, got: " + out);
        verify(engine).runCode(eq(55L), eq("python"), eq("print(1+1)"), eq(5));

        // Not enabled in agent config -> not exposed to LLM
        List<ToolCallback> notEnabled = invokeBuildTurnTools(cs, 55L,
                agentWithTools("[\"calculate\"]", "[]"), ctx(55L));
        assertFalse(notEnabled.stream().anyMatch(c -> "executeSandboxPython".equals(c.getToolDefinition().name())));
    }

    @Test
    void legacyElevenArgConstructionWithoutSetterDoesNotNpeOrExposeSandbox() throws Exception {
        ChatService cs = buildChatService(realAgentTools(), mock(AgentService.class));

        List<ToolCallback> tools = invokeBuildTurnTools(cs, 1L,
                agentWithTools("[\"executeSandboxPython\",\"calculate\"]", "[]"), ctx(1L));

        assertTrue(tools.stream().anyMatch(c -> "calculate".equals(c.getToolDefinition().name())));
        assertFalse(tools.stream().anyMatch(c -> "executeSandboxPython".equals(c.getToolDefinition().name())));
    }
}
