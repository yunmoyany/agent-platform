package com.agent.platform.seedguard;

import com.agent.platform.common.CryptoUtil;
import com.agent.platform.config.BootstrapDataInitializer;
import com.agent.platform.entity.AiAgent;
import com.agent.platform.entity.SysUser;
import com.agent.platform.mapper.AgentMapper;
import com.agent.platform.mapper.KnowledgeBaseMapper;
import com.agent.platform.mapper.McpServerMapper;
import com.agent.platform.mapper.ModelProviderMapper;
import com.agent.platform.mapper.UserMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.Environment;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Seed admin / bootstrap account security guard regression.
 *
 * <p>Covers: prod profile must not seed a known-weak admin when the initial password is missing or
 * dictionary/short; dev/test keeps the legacy fallback; concurrent double-seed races are tolerated
 * via {@link DuplicateKeyException} re-select; seeded built-in agents never enable the sandbox
 * Python tool by default.</p>
 */
class BootstrapAdminSeedGuardTest {

    private static final String STRONG_ADMIN_PASSWORD = "StrongAdmin#2026!random7x";

    private UserMapper userMapper;
    private ModelProviderMapper providerMapper;
    private AgentMapper agentMapper;
    private KnowledgeBaseMapper kbMapper;
    private McpServerMapper mcpMapper;
    private PasswordEncoder encoder;
    private CryptoUtil crypto;

    @BeforeEach
    void setUp() {
        userMapper = mock(UserMapper.class);
        providerMapper = mock(ModelProviderMapper.class);
        agentMapper = mock(AgentMapper.class);
        kbMapper = mock(KnowledgeBaseMapper.class);
        mcpMapper = mock(McpServerMapper.class);
        encoder = mock(PasswordEncoder.class);
        crypto = mock(CryptoUtil.class);
        when(encoder.encode(anyString())).thenReturn("ENC-PW");
    }

    private BootstrapDataInitializer init(Environment env) {
        BootstrapDataInitializer initializer = new BootstrapDataInitializer(
                userMapper, providerMapper, agentMapper, kbMapper, mcpMapper, encoder, crypto);
        if (env != null) {
            ReflectionTestUtils.setField(initializer, "environment", env);
        }
        return initializer;
    }

    private Environment env(String... profiles) {
        Environment environment = mock(Environment.class);
        when(environment.getActiveProfiles()).thenReturn(profiles);
        return environment;
    }

    private void stubBackgroundSeeds() {
        when(providerMapper.selectOne(any())).thenReturn(null);
        when(kbMapper.selectOne(any())).thenReturn(null);
        when(mcpMapper.selectOne(any())).thenReturn(null);
        when(agentMapper.selectCount(any())).thenReturn(0L);
    }

    @Test
    @DisplayName("prod 下未配置初始密码：拒绝播种 admin，不产生插入")
    void prodBlankPasswordRejectsAdminSeed() {
        when(userMapper.selectOne(any())).thenReturn(null);
        BootstrapDataInitializer initializer = init(env("prod"));
        ReflectionTestUtils.setField(initializer, "adminInitialPassword", "");

        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> initializer.run(null));
        assertTrue(ex.getMessage().contains("prod"), ex.getMessage());
        verify(userMapper, never()).insert(any(SysUser.class));
    }

    @Test
    @DisplayName("prod 下配置短口令/字典弱口令：拒绝播种 admin")
    void prodWeakPasswordRejectsAdminSeed() {
        when(userMapper.selectOne(any())).thenReturn(null);

        BootstrapDataInitializer shortPw = init(env("prod"));
        ReflectionTestUtils.setField(shortPw, "adminInitialPassword", "abc123");
        assertThrows(IllegalStateException.class, () -> shortPw.run(null));

        BootstrapDataInitializer dictPw = init(env("prod"));
        ReflectionTestUtils.setField(dictPw, "adminInitialPassword", "admin123");
        assertThrows(IllegalStateException.class, () -> dictPw.run(null));

        verify(userMapper, never()).insert(any(SysUser.class));
    }

    @Test
    @DisplayName("prod 下显式强密码：播种编码后的 ADMIN 账号，口令不明文落库")
    void prodStrongPasswordSeedsEncodedAdmin() {
        SysUser existing = null;
        when(userMapper.selectOne(any())).thenReturn(existing);
        stubBackgroundSeeds();
        BootstrapDataInitializer initializer = init(env("prod"));
        ReflectionTestUtils.setField(initializer, "adminInitialPassword", STRONG_ADMIN_PASSWORD);

        initializer.run(null);

        org.mockito.ArgumentCaptor<SysUser> captor = org.mockito.ArgumentCaptor.forClass(SysUser.class);
        verify(userMapper).insert(captor.capture());
        SysUser admin = captor.getValue();
        assertEquals("admin", admin.getUsername());
        assertEquals("ADMIN", admin.getRole());
        assertEquals("ENC-PW", admin.getPasswordHash(), "口令必须经过编码器");
        assertFalse(STRONG_ADMIN_PASSWORD.equals(admin.getPasswordHash()));
    }

    @Test
    @DisplayName("dev/test 未配置密码：保持既有 admin123 回退行为不变")
    void devBlankPasswordKeepsLegacyFallback() {
        when(userMapper.selectOne(any())).thenReturn(null);
        stubBackgroundSeeds();
        BootstrapDataInitializer initializer = init(null); // 无 Environment，等同 dev/test 单测环境
        ReflectionTestUtils.setField(initializer, "adminInitialPassword", "");

        initializer.run(null);

        verify(encoder).encode("admin123");
        verify(userMapper).insert(any(SysUser.class));
    }

    @Test
    @DisplayName("并发重复播种：admin 唯一键冲突视为已存在，回查复用，不二次插入")
    void duplicateKeyOnAdminInsertIsTreatedAsExisting() {
        SysUser existingAdmin = new SysUser();
        existingAdmin.setId(7L);
        existingAdmin.setUsername("admin");
        when(userMapper.selectOne(any())).thenReturn(null, existingAdmin);
        when(userMapper.insert(any(SysUser.class)))
                .thenThrow(new DuplicateKeyException("uk_username"));
        stubBackgroundSeeds();

        BootstrapDataInitializer initializer = init(null);
        initializer.run(null);

        verify(userMapper, org.mockito.Mockito.times(1)).insert(any(SysUser.class));
    }

    @Test
    @DisplayName("prod 下 admin 已存在：不重复播种、不因弱口令校验中断")
    void prodExistingAdminIsNotRejected() {
        SysUser existing = new SysUser();
        existing.setId(2L);
        existing.setUsername("admin");
        when(userMapper.selectOne(any())).thenReturn(existing);
        stubBackgroundSeeds();

        BootstrapDataInitializer initializer = init(env("prod"));
        ReflectionTestUtils.setField(initializer, "adminInitialPassword", "");
        initializer.run(null);

        verify(userMapper, never()).insert(any(SysUser.class));
    }

    @Test
    @DisplayName("种子内置 agent 默认不启用沙箱 Python 工具")
    void seedAgentsNeverEnableSandboxPythonTool() throws Exception {
        SysUser existing = new SysUser();
        existing.setId(1L);
        when(userMapper.selectOne(any())).thenReturn(existing);
        stubBackgroundSeeds();
        BootstrapDataInitializer initializer = init(null);

        initializer.run(null);

        org.mockito.ArgumentCaptor<AiAgent> captor = org.mockito.ArgumentCaptor.forClass(AiAgent.class);
        verify(agentMapper, org.mockito.Mockito.times(3)).insert(captor.capture());
        List<AiAgent> agents = captor.getAllValues();
        ObjectMapper mapper = new ObjectMapper();
        for (AiAgent agent : agents) {
            var node = mapper.readTree(agent.getEnabledToolsJson());
            boolean usesReadOnlySql = false;
            for (var child : node) {
                String tool = child.asText();
                assertFalse("executeSandboxPython".equals(tool),
                        "seed agent " + agent.getName() + " must not enable sandbox Python tool");
                if ("executeReadOnlySql".equals(tool)) {
                    usesReadOnlySql = true;
                }
            }
            if (usesReadOnlySql) {
                var approvalNode = mapper.readTree(agent.getApprovalToolsJson());
                assertTrue(approvalNode.size() > 0,
                        "seed agent " + agent.getName() + " readOnlySql must be HITL approval-gated");
            }
            assertNotNull(agent.getEnabledToolsJson());
        }
    }
}
