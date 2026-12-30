package com.agent.platform.providerguard;

import com.agent.platform.common.CryptoUtil;
import com.agent.platform.entity.AiModelProvider;
import com.agent.platform.mapper.ModelProviderMapper;
import com.agent.platform.service.ModelProviderService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 红队：系统级 Provider（userId 可能为 null）按 id 解析时不得因 {@code userId.equals} 空指针崩溃。
 */
class ProviderSystemProviderNullSafetyRedteamTest {

    @Test
    @DisplayName("系统 Provider userId 为 null 时按 id 解析不抛 NPE")
    void resolveSystemProviderWithNullUserIdMustNotNpe() {
        ModelProviderMapper mapper = mock(ModelProviderMapper.class);
        CryptoUtil crypto = mock(CryptoUtil.class);

        AiModelProvider system = new AiModelProvider();
        system.setId(11L);
        system.setUserId(null); // 系统预置行可能无归属用户
        system.setIsSystem(1);
        system.setEnabled(1);
        system.setProviderType("DEEPSEEK");
        system.setBaseUrl("https://api.deepseek.com/v1");
        system.setDefaultModel("deepseek-chat");
        system.setApiKeyEnc("enc::x");
        when(mapper.selectById(11L)).thenReturn(system);

        ModelProviderService service = new ModelProviderService(mapper, crypto, new ObjectMapper());
        AiModelProvider resolved = assertDoesNotThrow(() -> service.resolveProvider(7L, 11L));
        assertEquals(11L, resolved.getId());
    }

    @Test
    @DisplayName("他人私有 Provider 按 id 解析不可见（返回兜底或失败，不泄露记录）")
    void foreignPrivateProviderIsNotResolvedById() {
        ModelProviderMapper mapper = mock(ModelProviderMapper.class);
        CryptoUtil crypto = mock(CryptoUtil.class);

        AiModelProvider foreign = new AiModelProvider();
        foreign.setId(12L);
        foreign.setUserId(99L);
        foreign.setIsSystem(0);
        foreign.setEnabled(1);
        foreign.setProviderType("CUSTOM");
        foreign.setBaseUrl("https://api.example.com/v1");
        foreign.setDefaultModel("m");
        foreign.setApiKeyEnc("enc::x");
        when(mapper.selectById(12L)).thenReturn(foreign);
        when(mapper.selectList(org.mockito.ArgumentMatchers.any())).thenReturn(java.util.List.of());

        ModelProviderService service = new ModelProviderService(mapper, crypto, new ObjectMapper());
        // 归属不符：不应返回该记录；兜底为空时抛业务异常，绝不 NPE 或回显密文。
        assertThrows(RuntimeException.class, () -> service.resolveProvider(7L, 12L));
    }
}
