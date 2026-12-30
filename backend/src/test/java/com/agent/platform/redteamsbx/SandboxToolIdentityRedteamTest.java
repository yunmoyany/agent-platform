package com.agent.platform.redteamsbx;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.service.sandbox.SandboxExecutionService;
import com.agent.platform.service.sandbox.SandboxRunResult;
import com.agent.platform.tool.SandboxAgentTools;
import com.agent.platform.tool.ToolContextHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.lang.reflect.Method;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Red-team wave C: sandbox tool identity binding, schema exposure and output sanitization.
 */
class SandboxToolIdentityRedteamTest {

    private final SandboxExecutionService sandboxService = mock(SandboxExecutionService.class);
    private final SandboxAgentTools tools = new SandboxAgentTools(sandboxService);

    @AfterEach
    void cleanup() {
        ToolContextHolder.clear();
        SecurityContextHolder.clearContext();
    }

    @Test
    void toolSchemaExposesNoUserIdFieldAndMethodHasNoIdentityParameter() throws Exception {
        var cbs = org.springframework.ai.support.ToolCallbacks.from(tools);
        assertEquals(1, cbs.length);
        assertEquals("executeSandboxPython", cbs[0].getToolDefinition().name());
        String schema = cbs[0].getToolDefinition().inputSchema();
        assertFalse(schema.contains("\"userId\""), "model must not supply userId");
        assertFalse(schema.contains("\"userId\"".replace("\"", "")), "userId must not appear in schema");
        assertTrue(schema.contains("code"));
        assertTrue(schema.contains("timeoutSeconds"));

        Method m = SandboxAgentTools.class.getDeclaredMethod("executeSandboxPython", String.class, Integer.class);
        assertEquals(2, m.getParameters().length, "identity is never a tool argument");
    }

    @Test
    void toolContextHolderUserIdWinsAndForgedUserIdIsIgnored() {
        ToolContextHolder.bind(1001L);
        when(sandboxService.runCode(eq(1001L), eq("python"), eq("print(1)"), isNull()))
                .thenReturn(completed("ok\n"));

        String out = tools.executeSandboxPython("print(1)", null);

        assertTrue(out.contains("COMPLETED"));
        verify(sandboxService).runCode(eq(1001L), eq("python"), eq("print(1)"), isNull());
        verify(sandboxService, never()).runCode(eq(2002L), any(), any(), any());
    }

    @Test
    void missingBothSecurityAndToolContextReturnsGracefulMessageWithoutCrash() {
        String out = tools.executeSandboxPython("print(1)", null);
        assertTrue(out.contains("身份"));
        verifyNoInteractions(sandboxService);
    }

    @Test
    void completedResultMustNotLeakJdbcUrlPrivateIpOrHostAbsolutePath() {
        ToolContextHolder.bind(1001L);
        String leakedStdout = "result=1; jdbc:mysql://10.1.2.3:3306/secret_db; C:\\Users\\host\\secret\\token.txt";
        String leakedStderr = "at com.agent.platform.tool.SandboxAgentTools.unsafe()\n/home/agent/private/key";
        when(sandboxService.runCode(eq(1001L), any(), any(), any()))
                .thenReturn(new SandboxRunResult(true, "COMPLETED", 0, leakedStdout, leakedStderr,
                        false, false, 12L, "执行完成"));

        String out = tools.executeSandboxPython("print(1)", null);

        assertFalse(out.contains("jdbc:mysql"), "JDBC URL must be masked");
        assertFalse(out.contains("10.1.2.3"), "private IPv4 must be masked");
        assertFalse(out.contains("secret_db"), "database name must be masked");
        assertFalse(out.contains("C:\\Users\\host"), "host Windows path must be masked");
        assertFalse(out.contains("home/agent"), "host absolute path must be masked");
        assertFalse(out.contains("at com.agent.platform"), "stack trace frame must be masked");
    }

    @Test
    void businessExceptionIsReturnedAsFriendlyTextWithoutInternalLeak() {
        ToolContextHolder.bind(1001L);
        when(sandboxService.runCode(eq(1001L), any(), any(), any()))
                .thenThrow(new BusinessException(ErrorCode.TOO_MANY_REQUESTS, "代码沙箱调用过于频繁（每用户每分钟上限 20 次）"));

        String out = tools.executeSandboxPython("print(1)", null);

        assertTrue(out.contains("429"));
        assertTrue(out.contains("频繁"));
        assertFalse(out.contains("10.0.0.99"));
    }

    private static SandboxRunResult completed(String stdout) {
        return new SandboxRunResult(true, "COMPLETED", 0, stdout, "", false, false, 10L, "执行完成");
    }
}
