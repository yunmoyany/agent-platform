package com.agent.platform.repro2;

import com.agent.platform.common.CryptoUtil;
import com.agent.platform.config.BootstrapDataInitializer;
import com.agent.platform.entity.AiAgent;
import com.agent.platform.entity.AiKnowledgeBase;
import com.agent.platform.entity.AiMcpServer;
import com.agent.platform.entity.AiModelProvider;
import com.agent.platform.entity.SysUser;
import com.agent.platform.mapper.AgentMapper;
import com.agent.platform.mapper.KnowledgeBaseMapper;
import com.agent.platform.mapper.McpServerMapper;
import com.agent.platform.mapper.ModelProviderMapper;
import com.agent.platform.mapper.UserMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.ArgumentCaptor;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * Bootstrap 幂等与安全性边界测试（对应审计方向：内置 agent / 默认 admin / 系统供应商的播种逻辑）。
 *
 * <p>黑盒口径：只通过各 mapper 的插入/更新交互与捕获实体断言公开播种结果，不绑定内部私有方法。
 * 两次 `run(...)` 模拟应用重复启动；mapper 用 Mockito 模拟 DB 已落库状态。</p>
 */
@Timeout(value = 20)
class BootstrapEdgeReproTest {

    private BootstrapDataInitializer newInitializer(UserMapper userMapper,
                                                    ModelProviderMapper providerMapper,
                                                    AgentMapper agentMapper,
                                                    KnowledgeBaseMapper kbMapper,
                                                    McpServerMapper mcpMapper,
                                                    PasswordEncoder encoder,
                                                    CryptoUtil crypto) {
        return new BootstrapDataInitializer(userMapper, providerMapper, agentMapper, kbMapper,
                mcpMapper, encoder, crypto);
    }

    private BootstrapDataInitializer wiredMocks() {
        return newInitializer(
                mock(UserMapper.class), mock(ModelProviderMapper.class), mock(AgentMapper.class),
                mock(KnowledgeBaseMapper.class), mock(McpServerMapper.class),
                mock(PasswordEncoder.class), mock(CryptoUtil.class));
    }

    @Test
    @DisplayName("幂等: 重复启动不得第二次插入默认 admin 用户")
    void adminInsertedOnlyOnceAcrossTwoBootstraps() {
        UserMapper userMapper = mock(UserMapper.class);
        ModelProviderMapper providerMapper = mock(ModelProviderMapper.class);
        AgentMapper agentMapper = mock(AgentMapper.class);
        KnowledgeBaseMapper kbMapper = mock(KnowledgeBaseMapper.class);
        McpServerMapper mcpMapper = mock(McpServerMapper.class);
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        CryptoUtil crypto = mock(CryptoUtil.class);

        SysUser existingAdmin = new SysUser();
        existingAdmin.setId(1L);
        existingAdmin.setUsername("admin");
        when(userMapper.selectOne(any())).thenReturn(null, existingAdmin);
        when(providerMapper.selectOne(any())).thenReturn(null);
        when(kbMapper.selectOne(any())).thenReturn(null, new AiKnowledgeBase());
        when(mcpMapper.selectOne(any())).thenReturn(null, new AiMcpServer());
        when(agentMapper.selectCount(any())).thenReturn(0L, 3L);
        when(encoder.encode(anyString())).thenReturn("ENC-PW");

        BootstrapDataInitializer initializer = newInitializer(userMapper, providerMapper, agentMapper,
                kbMapper, mcpMapper, encoder, crypto);

        initializer.run(null);
        initializer.run(null);

        verify(userMapper, times(1)).insert(any(SysUser.class));
    }

    @Test
    @DisplayName("安全: 播种的 admin 使用编码后口令、ADMIN 角色，口令不得明文落库")
    void adminPasswordIsEncodedAndRoleIsAdmin() {
        UserMapper userMapper = mock(UserMapper.class);
        when(userMapper.selectOne(any())).thenReturn(null);
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        when(encoder.encode("admin123")).thenReturn("ENC-PW");

        BootstrapDataInitializer initializer = newInitializer(
                userMapper, mock(ModelProviderMapper.class), mock(AgentMapper.class),
                mock(KnowledgeBaseMapper.class), mock(McpServerMapper.class), encoder, mock(CryptoUtil.class));

        initializer.run(null);

        ArgumentCaptor<SysUser> captor = ArgumentCaptor.forClass(SysUser.class);
        verify(userMapper).insert(captor.capture());
        SysUser admin = captor.getValue();
        assertEquals("admin", admin.getUsername());
        assertEquals("ADMIN", admin.getRole());
        assertNotNull(admin.getPasswordHash());
        assertNotEquals("admin123", admin.getPasswordHash(), "口令必须经过编码器，不得明文");
        assertEquals("ENC-PW", admin.getPasswordHash());
    }

    @Test
    @DisplayName("幂等: 内置 agent 第二次启动不得重复插入")
    void builtinAgentsInsertedOnlyOnceOnSecondBootstrap() {
        UserMapper userMapper = mock(UserMapper.class);
        SysUser admin = new SysUser();
        admin.setId(1L);
        when(userMapper.selectOne(any())).thenReturn(admin);
        AgentMapper agentMapper = mock(AgentMapper.class);
        // 第一次：尚未播种（0 条）；第二次：DB 已有 3 条内置 agent
        when(agentMapper.selectCount(any())).thenReturn(0L, 3L);

        BootstrapDataInitializer initializer = newInitializer(userMapper, mock(ModelProviderMapper.class),
                agentMapper, mock(KnowledgeBaseMapper.class), mock(McpServerMapper.class),
                mock(PasswordEncoder.class), mock(CryptoUtil.class));

        initializer.run(null);
        initializer.run(null);

        verify(agentMapper, times(3)).insert(any(AiAgent.class));
    }

    @Test
    @DisplayName("配置缺失: 未配置任何 API Key 时，内置 agent 不得绑定无效 providerId / 写死无效模型名")
    void noApiKeyBootstrapAgentsAvoidInvalidProviderBinding() {
        UserMapper userMapper = mock(UserMapper.class);
        SysUser admin = new SysUser();
        admin.setId(1L);
        when(userMapper.selectOne(any())).thenReturn(admin);
        AgentMapper agentMapper = mock(AgentMapper.class);
        when(agentMapper.selectCount(any())).thenReturn(0L);

        BootstrapDataInitializer initializer = newInitializer(userMapper, mock(ModelProviderMapper.class),
                agentMapper, mock(KnowledgeBaseMapper.class), mock(McpServerMapper.class),
                mock(PasswordEncoder.class), mock(CryptoUtil.class));
        // 所有 @Value API Key 保持默认空白

        initializer.run(null);

        ArgumentCaptor<AiAgent> captor = ArgumentCaptor.forClass(AiAgent.class);
        verify(agentMapper, times(3)).insert(captor.capture());
        List<AiAgent> agents = captor.getAllValues();
        for (AiAgent agent : agents) {
            assertNull(agent.getProviderId(), "无可用供应商时 providerId 必须为 null，不得引用不存在的供应商");
            assertTrue(agent.getModelName() == null || agent.getModelName().isBlank(),
                    "无可用供应商时模型名必须为空，不得写死无效模型");
            assertEquals(1, agent.getIsBuiltin());
        }
    }

    @Test
    @DisplayName("幂等: 已存在的系统供应商已有 Key 时，第二次启动不得覆盖已有 Key")
    void existingProviderKeyIsNotOverwrittenOnSecondBootstrap() {
        UserMapper userMapper = mock(UserMapper.class);
        SysUser admin = new SysUser();
        admin.setId(1L);
        when(userMapper.selectOne(any())).thenReturn(admin);

        ModelProviderMapper providerMapper = mock(ModelProviderMapper.class);
        AiModelProvider existing = new AiModelProvider();
        existing.setId(5L);
        existing.setIsSystem(1);
        existing.setProviderType("ZHIPU");
        existing.setApiKeyEnc("enc::existing-key");
        when(providerMapper.selectOne(any())).thenReturn(null, existing);

        CryptoUtil crypto = mock(CryptoUtil.class);
        when(crypto.encrypt(anyString())).thenReturn("enc::new");

        BootstrapDataInitializer initializer = newInitializer(userMapper, providerMapper,
                mock(AgentMapper.class), mock(KnowledgeBaseMapper.class), mock(McpServerMapper.class),
                mock(PasswordEncoder.class), crypto);
        ReflectionTestUtils.setField(initializer, "glmApiKey", "sk-glm-rotation");

        initializer.run(null);
        initializer.run(null);

        verify(providerMapper, never()).updateById(any(AiModelProvider.class));
        // 仅第一次插入时加密一次；第二次命中已有 Key，不得再加密/覆盖
        verify(crypto, times(1)).encrypt(anyString());
    }
}
