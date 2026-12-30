package com.agent.platform.tool;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.security.AuthUser;
import com.agent.platform.service.sandbox.SandboxExecutionService;
import com.agent.platform.service.sandbox.SandboxRunResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SandboxAgentToolsTest {

    private final SandboxExecutionService sandboxService = mock(SandboxExecutionService.class);
    private final SandboxAgentTools tools = new SandboxAgentTools(sandboxService);

    @AfterEach
    void cleanup() {
        ToolContextHolder.clear();
        SecurityContextHolder.clearContext();
    }

    @Test
    void completedResultFormatsOutputAndBindsUserFromToolContextHolder() {
        ToolContextHolder.bind(77L);
        when(sandboxService.runCode(eq(77L), eq("python"), eq("print(21*2)"), eq(5)))
                .thenReturn(new SandboxRunResult(true, "COMPLETED", 0, "42\n", "",
                        false, false, 18L, "执行完成"));

        String out = tools.executeSandboxPython("print(21*2)", 5);

        assertTrue(out.contains("COMPLETED"));
        assertTrue(out.contains("42\n"));
        verify(sandboxService).runCode(eq(77L), eq("python"), eq("print(21*2)"), eq(5));
        verify(sandboxService, never()).runCode(eq(999L), any(), any(), any());
    }

    @Test
    void toolSchemaDoesNotExposeUserIdParameterToModel() {
        ToolContextHolder.bind(77L);
        var cbs = org.springframework.ai.support.ToolCallbacks.from(tools);
        assertEquals(1, cbs.length);
        assertEquals("executeSandboxPython", cbs[0].getToolDefinition().name());
        String schema = cbs[0].getToolDefinition().inputSchema();
        assertFalse(schema.contains("\"userId\""), "Model must never supply userId for sandbox execution");
        assertTrue(schema.contains("code"));
    }

    @Test
    void fallsBackToSecurityContextUserIdWhenToolContextHolderAbsent() {
        AuthUser principal = new AuthUser(88L, "u88", "USER", "jti");
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, List.of()));
        when(sandboxService.runCode(eq(88L), eq("python"), any(), isNull()))
                .thenReturn(new SandboxRunResult(true, "COMPLETED", 0, "ok\n", "",
                        false, false, 10L, "执行完成"));

        String out = tools.executeSandboxPython("print('ok')", null);

        assertTrue(out.contains("COMPLETED"));
        verify(sandboxService).runCode(eq(88L), eq("python"), eq("print('ok')"), isNull());
    }

    @Test
    void missingIdentityDoesNotInvokeSandbox() {
        String out = tools.executeSandboxPython("print(1)", null);
        assertTrue(out.contains("身份"));
        verifyNoInteractions(sandboxService);
    }

    @Test
    void disabledAndDockerUnavailableClearlyIndicateCodeWasNotExecuted() {
        ToolContextHolder.bind(7L);
        when(sandboxService.runCode(eq(7L), eq("python"), any(), any()))
                .thenReturn(new SandboxRunResult(false, "DISABLED", -1, "", "",
                        false, false, 0L, "沙箱默认关闭"))
                .thenReturn(new SandboxRunResult(false, "DOCKER_UNAVAILABLE", -1, "", "",
                        false, false, 5L, "Docker 守护进程不可用"));

        String disabled = tools.executeSandboxPython("print(1)", null);
        String unavailable = tools.executeSandboxPython("print(1)", null);

        assertTrue(disabled.contains("DISABLED") && disabled.contains("未执行任何代码"));
        assertTrue(unavailable.contains("DOCKER_UNAVAILABLE") && unavailable.contains("未执行任何代码"));
    }

    @Test
    void failureAndTimeoutIncludeStderrAndPartialStdoutForModelSelfCorrection() {
        ToolContextHolder.bind(7L);
        when(sandboxService.runCode(eq(7L), eq("python"), any(), any()))
                .thenReturn(new SandboxRunResult(false, "FAILED", 1, "before-crash\n",
                        "ZeroDivisionError: division by zero", true, false, 9L, "代码执行失败（退出码 1）"))
                .thenReturn(new SandboxRunResult(false, "TIMEOUT", -1, "iter=100\n", "",
                        false, false, 1000L, "代码执行超时（上限 1 秒），沙箱容器已强制终止清理"));

        String failed = tools.executeSandboxPython("print(1/0)", null);
        String timeout = tools.executeSandboxPython("while True: pass", 1);

        assertTrue(failed.contains("ZeroDivisionError"));
        assertTrue(failed.contains("before-crash"));
        assertTrue(failed.contains("已截断"));
        assertTrue(timeout.contains("TIMEOUT") && timeout.contains("iter=100") && timeout.contains("超时"));
    }

    @Test
    void rateLimitAndUnexpectedExceptionsAreSanitizedWithoutInternalLeaks() {
        ToolContextHolder.bind(7L);
        when(sandboxService.runCode(eq(7L), eq("python"), any(), any()))
                .thenThrow(new BusinessException(ErrorCode.TOO_MANY_REQUESTS, "代码沙箱调用过于频繁"))
                .thenThrow(new RuntimeException("jdbc:mysql://10.0.0.99:3306/secret_db connection refused"));

        String limited = tools.executeSandboxPython("print(1)", null);
        String unexpected = tools.executeSandboxPython("print(2)", null);

        assertTrue(limited.contains("429"));
        assertTrue(limited.contains("频繁"));
        assertFalse(unexpected.contains("10.0.0.99"));
        assertFalse(unexpected.contains("jdbc:mysql"));
        assertFalse(unexpected.contains("secret_db"));
    }

    @Test
    void agentToolsCatalogExposesSandboxAsHighRiskOptInTool() {
        List<Map<String, String>> catalog = AgentTools.catalog();
        Map<String, String> entry = catalog.stream()
                .filter(m -> "executeSandboxPython".equals(m.get("name")))
                .findFirst().orElseThrow();
        assertEquals("HIGH", entry.get("risk"));
        assertNotNull(entry.get("label"));
    }
}
