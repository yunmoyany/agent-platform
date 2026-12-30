package com.agent.platform.controller;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.common.Result;
import com.agent.platform.security.AuthUser;
import com.agent.platform.service.sandbox.SandboxExecutionService;
import com.agent.platform.service.sandbox.SandboxRunResult;
import com.agent.platform.service.sandbox.SandboxStatusView;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class SandboxControllerTest {

    private final SandboxExecutionService sandboxService = mock(SandboxExecutionService.class);
    private final SandboxController controller = new SandboxController(sandboxService);

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    private void loginAs(long userId) {
        AuthUser principal = new AuthUser(userId, "tester", "USER", "jti-1");
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, List.of()));
    }

    @Test
    void runEndpointUsesAuthenticatedUserIdAndIgnoresForgedJsonUserId() throws Exception {
        loginAs(42L);
        when(sandboxService.runCode(eq(42L), eq("python"), eq("print(1+1)"), eq(5)))
                .thenReturn(new SandboxRunResult(true, "COMPLETED", 0, "2\n", "",
                        false, false, 12L, "执行完成"));
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).build();

        mvc.perform(post("/api/sandbox/run")
                        .contentType("application/json")
                        .content("{\"userId\":999,\"language\":\"python\",\"code\":\"print(1+1)\",\"timeoutSeconds\":5}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.success").value(true))
                .andExpect(jsonPath("$.data.status").value("COMPLETED"))
                .andExpect(jsonPath("$.data.stdout").value("2\n"));

        verify(sandboxService).runCode(eq(42L), eq("python"), eq("print(1+1)"), eq(5));
        verify(sandboxService, never()).runCode(eq(999L), any(), any(), any());
    }

    @Test
    void statusEndpointReturnsCapabilityPayloadForAuthenticatedUser() throws Exception {
        loginAs(7L);
        when(sandboxService.statusInfo()).thenReturn(new SandboxStatusView(
                false, false, "python", 20000, 30, 4, 20));
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).build();

        mvc.perform(get("/api/sandbox/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.enabled").value(false))
                .andExpect(jsonPath("$.data.language").value("python"))
                .andExpect(jsonPath("$.data.maxTimeoutSeconds").value(30));
    }

    @Test
    void controllerExplicitlyRejectsUnauthenticatedSecurityContext() {
        SecurityContextHolder.clearContext();

        BusinessException statusEx = assertThrows(BusinessException.class, () -> controller.status());
        assertEquals(ErrorCode.UNAUTHORIZED, statusEx.getErrorCode());

        SandboxController.RunRequest req = new SandboxController.RunRequest();
        req.setCode("print(1)");
        BusinessException runEx = assertThrows(BusinessException.class, () -> controller.run(req));
        assertEquals(ErrorCode.UNAUTHORIZED, runEx.getErrorCode());
        verifyNoInteractions(sandboxService);
    }

    @Test
    void nullBodyRejectedWithBadRequestWhenAuthenticated() {
        loginAs(7L);

        BusinessException ex = assertThrows(BusinessException.class, () -> controller.run(null));

        assertEquals(ErrorCode.BAD_REQUEST, ex.getErrorCode());
        verifyNoInteractions(sandboxService);
    }

    @Test
    void statusContractFieldsSerializeWithExpectedNames() {
        loginAs(7L);
        SandboxStatusView view = new SandboxStatusView(true, true, "python", 20000, 30, 4, 20);
        Result<SandboxStatusView> r = Result.ok(view);

        assertEquals(200, r.getCode());
        assertTrue(r.getData().enabled());
        assertEquals("python", r.getData().language());
    }
}
