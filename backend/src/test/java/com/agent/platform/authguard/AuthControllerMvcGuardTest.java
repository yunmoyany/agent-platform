package com.agent.platform.authguard;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.common.GlobalExceptionHandler;
import com.agent.platform.controller.AuthController;
import com.agent.platform.security.AuthUser;
import com.agent.platform.service.AuthService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * Auth 控制器 HTTP 切片守卫：注册/登录/资料接口的入参绑定、匿名访问与身份归属。
 *
 * <p>身份归属：`/api/auth/me` 的目标用户必须取自 SecurityContext，控制器不接受 body/path 中的 userId；
 * 匿名访问必须 401。</p>
 */
class AuthControllerMvcGuardTest {

    private MockMvc mvc(AuthService service) {
        return MockMvcBuilders.standaloneSetup(new AuthController(service))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("注册成功仅透传白名单字段（username/password/nickname），服务层不接触特权字段")
    void registerOnlyBindsWhitelistedFields() throws Exception {
        AuthService service = mock(AuthService.class);
        when(service.register(anyString(), anyString(), any()))
                .thenReturn(Map.of("token", "t", "user",
                        Map.of("id", 1, "username", "attacker", "role", "USER")));

        mvc(service).perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"attacker\",\"password\":\"123456\",\"nickname\":\"hacker\","
                                + "\"role\":\"ADMIN\",\"roleId\":1,\"isAdmin\":true,\"status\":0,\"id\":999}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        verify(service).register(eq("attacker"), eq("123456"), eq("hacker"));
        verify(service, never()).register(anyString(), anyString(), eq("ADMIN"));
    }

    @Test
    @DisplayName("注册：空白用户名被 Bean Validation 拦截为 400")
    void blankUsernameRejected400() throws Exception {
        mvc(mock(AuthService.class)).perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"   \",\"password\":\"123456\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));
    }

    @Test
    @DisplayName("注册：短密码被 Bean Validation 拦截为 400")
    void shortPasswordRejected400() throws Exception {
        mvc(mock(AuthService.class)).perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"attacker\",\"password\":\"123\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));
    }

    @Test
    @DisplayName("登录失败统一返回 401 与通用提示，不区分用户不存在/密码错误")
    void loginFailureIsUnauthorizedWithGenericMessage() throws Exception {
        AuthService service = mock(AuthService.class);
        when(service.login(anyString(), anyString()))
                .thenThrow(new BusinessException(ErrorCode.UNAUTHORIZED, "用户名或密码错误"));

        mvc(service).perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"wrong\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401))
                .andExpect(jsonPath("$.message").value("用户名或密码错误"));
    }

    @Test
    @DisplayName("匿名访问 /api/auth/me 返回 401")
    void anonymousMeIsUnauthorized() throws Exception {
        mvc(mock(AuthService.class)).perform(get("/api/auth/me"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401));
    }

    @Test
    @DisplayName("/me 仅返回当前认证上下文用户，不读取 body/path 中的 userId")
    void meReturnsCurrentContextUserOnly() throws Exception {
        AuthService service = mock(AuthService.class);
        when(service.profile(7L)).thenReturn(Map.of("id", 7, "username", "me", "role", "USER"));

        Authentication auth = new UsernamePasswordAuthenticationToken(
                new AuthUser(7L, "me", "USER", "jti-1"), "token", List.of());
        SecurityContextHolder.getContext().setAuthentication(auth);

        mvc(service).perform(get("/api/auth/me"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(7))
                .andExpect(jsonPath("$.data.username").value("me"));

        verify(service).profile(7L);
    }
}
