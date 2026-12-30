package com.agent.platform.authguard;

import com.agent.platform.common.BusinessException;
import com.agent.platform.entity.SysUser;
import com.agent.platform.mapper.KnowledgeBaseMapper;
import com.agent.platform.mapper.UserMapper;
import com.agent.platform.security.JwtUtil;
import com.agent.platform.service.AuthService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * 登录用户枚举（Username Enumeration）与时序侧信道守卫。
 *
 * <p>用户不存在与密码错误必须返回完全相同的文案/错误码；用户不存在时仍对固定占位哈希做一次 BCrypt 比较，
 * 均衡两条路径的响应耗时，避免通过耗时探测账号是否存在。</p>
 */
@Timeout(value = 20)
class AuthLoginEnumerationTest {

    private final UserMapper userMapper = mock(UserMapper.class);
    private final KnowledgeBaseMapper kbMapper = mock(KnowledgeBaseMapper.class);
    private final PasswordEncoder encoder = mock(PasswordEncoder.class);
    private final JwtUtil jwtUtil = new JwtUtil("unit-test-jwt-secret-key-at-least-32-bytes-long-2026", 3600);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final AuthService service = new AuthService(userMapper, kbMapper, encoder, jwtUtil, redis);

    @Test
    @DisplayName("用户不存在与密码错误返回相同文案与 401 错误码，不可枚举")
    void unknownUserAndWrongPasswordShareGenericResponse() {
        // 场景 1：用户不存在
        when(userMapper.selectOne(any())).thenReturn(null);
        BusinessException unknown = assertThrows(BusinessException.class,
                () -> service.login("ghost", "whatever-123"));

        // 场景 2：用户存在但密码错误
        SysUser user = new SysUser();
        user.setUsername("alice");
        user.setPasswordHash("bcrypt-hash-of-real-password");
        when(userMapper.selectOne(any())).thenReturn(user);
        when(encoder.matches(anyString(), anyString())).thenReturn(false);
        BusinessException wrong = assertThrows(BusinessException.class,
                () -> service.login("alice", "wrong-pass"));

        assertEquals("UNAUTHORIZED", unknown.getErrorCode().name());
        assertEquals("UNAUTHORIZED", wrong.getErrorCode().name());
        assertEquals(unknown.getMessage(), wrong.getMessage(), "两种失败场景文案必须一致，不得泄露账号是否存在");
        assertEquals("用户名或密码错误", unknown.getMessage());
    }

    @Test
    @DisplayName("用户不存在时仍执行占位哈希比较以均衡登录时序")
    void missingUserStillRunsDummyHashComparison() {
        when(userMapper.selectOne(any())).thenReturn(null);

        assertThrows(BusinessException.class, () -> service.login("ghost", "whatever-123"));

        // 占位哈希比较必须被调用一次，使匿名/不存在账号的耗时与真实账号 BCrypt 校验相当
        verify(encoder, atLeastOnce()).matches(anyString(), anyString());
    }
}
