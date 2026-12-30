package com.agent.platform.authguard;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.entity.AiKnowledgeBase;
import com.agent.platform.entity.SysUser;
import com.agent.platform.mapper.KnowledgeBaseMapper;
import com.agent.platform.mapper.UserMapper;
import com.agent.platform.security.JwtUtil;
import com.agent.platform.service.AuthService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * 注册接口批量赋值（Mass Assignment）提权守卫回归测试。
 *
 * <p>攻击面：注册 DTO 仅暴露 username/password/nickname；Service 显式强制角色为 USER、口令 BCrypt 编码落库，
 * 不接受请求体中的 role / roleId / isAdmin / status / id 等特权字段。本测试在 Service 边界捕获落库实体，
 * 锁定“默认普通用户角色 + 口令不明文 + 主键自增 + 实体无特权可写字段”的不变量。</p>
 */
@Timeout(value = 20)
class AuthRegisterGuardTest {

    private final UserMapper userMapper = mock(UserMapper.class);
    private final KnowledgeBaseMapper kbMapper = mock(KnowledgeBaseMapper.class);
    private final PasswordEncoder encoder = mock(PasswordEncoder.class);
    private final JwtUtil jwtUtil = new JwtUtil("unit-test-jwt-secret-key-at-least-32-bytes-long-2026", 3600);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final AuthService service = new AuthService(userMapper, kbMapper, encoder, jwtUtil, redis);

    @Test
    @DisplayName("注册强制普通用户角色、口令编码落库、主键自增，昵称缺省回退用户名")
    void registrationForcesPlainUserRoleAndEncodedPassword() {
        when(encoder.encode("123456")).thenReturn("ENC-PW");
        when(userMapper.selectOne(any())).thenReturn(null);
        // 模拟 MyBatis 主键回填：insert 后由数据库自增生成 id
        when(userMapper.insert(any(SysUser.class))).thenAnswer(inv -> {
            inv.getArgument(0, SysUser.class).setId(42L);
            return 1;
        });

        Map<String, Object> result = service.register(" Attacker ", "123456", "");

        ArgumentCaptor<SysUser> captor = ArgumentCaptor.forClass(SysUser.class);
        verify(userMapper).insert(captor.capture());
        SysUser user = captor.getValue();

        assertEquals("attacker", user.getUsername());
        assertEquals("USER", user.getRole(), "新注册用户角色必须强制为 USER，不得接受请求体中的特权角色");
        assertEquals(42L, user.getId(), "主键应由数据库自增回填，而非请求体传入");
        assertNotNull(user.getPasswordHash());
        assertNotEquals("123456", user.getPasswordHash(), "口令必须经编码器处理，不得明文落库");
        assertEquals("ENC-PW", user.getPasswordHash());
        assertEquals("attacker", user.getNickname(), "昵称缺省时回退规范化用户名");

        verify(kbMapper).insert(any(AiKnowledgeBase.class));
        assertNotNull(result.get("token"));
    }

    @Test
    @DisplayName("实体字段清单：不存在 status / isAdmin / roleId / enabled 等特权可写字段（批量赋值面清单）")
    void sysUserExposesNoWritablePrivilegeFields() {
        Set<String> fields = Arrays.stream(SysUser.class.getDeclaredFields())
                .map(Field::getName)
                .collect(Collectors.toSet());
        assertFalse(fields.contains("status"));
        assertFalse(fields.contains("isAdmin"));
        assertFalse(fields.contains("roleId"));
        assertFalse(fields.contains("enabled"));
        assertFalse(fields.contains("password"));
    }

    @Test
    @DisplayName("重名用户名（含大小写/空白变体）拒绝注册且不写库")
    void duplicateUsernameRejectedWithoutInsert() {
        SysUser existing = new SysUser();
        existing.setUsername("admin");
        when(userMapper.selectOne(any())).thenReturn(existing);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.register(" ADMIN ", "123456", "hacker"));
        assertEquals("CONFLICT", ex.getErrorCode().name());
        verify(userMapper, never()).insert(any(SysUser.class));
        verify(kbMapper, never()).insert(any(AiKnowledgeBase.class));
    }

    @Test
    @DisplayName("已存在用户冲突时返回 CONFLICT 而非 500")
    void duplicateUsernameErrorCodeIsConflict() {
        SysUser existing = new SysUser();
        existing.setUsername("bob");
        when(userMapper.selectOne(any())).thenReturn(existing);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.register("bob", "123456", ""));
        assertEquals(ErrorCode.CONFLICT, ex.getErrorCode());
    }
}
