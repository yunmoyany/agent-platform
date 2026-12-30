package com.agent.platform.providerguard;

import com.agent.platform.common.BusinessException;
import com.agent.platform.entity.AiModelProvider;
import com.agent.platform.service.DynamicChatModelFactory;
import com.agent.platform.service.ModelProviderService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 红队：动态模型工厂在缺 Key / 构造路径上不得把明文 API Key 带进异常文本或日志线索。
 */
class DynamicChatModelFactoryGuardRedteamTest {

    private AiModelProvider provider(String type, String baseUrl, String apiKeyEnc) {
        AiModelProvider p = new AiModelProvider();
        p.setId(1L);
        p.setName("测试供应商");
        p.setProviderType(type);
        p.setBaseUrl(baseUrl);
        p.setCompletionsPath("/v1/chat/completions");
        p.setDefaultModel("m");
        p.setApiKeyEnc(apiKeyEnc);
        return p;
    }

    @Test
    @DisplayName("非 OLLAMA 供应商缺 Key 时抛友好业务异常，消息不含 Bearer/明文 Key")
    void missingKeyFriendlyMessageWithoutKeyLeak() {
        ModelProviderService providerService = mock(ModelProviderService.class);
        when(providerService.decryptApiKey(org.mockito.ArgumentMatchers.any())).thenReturn("");

        DynamicChatModelFactory factory = new DynamicChatModelFactory(providerService);
        AiModelProvider p = provider("OPENAI_COMPATIBLE", "https://api.deepseek.com/v1", "enc::x");

        BusinessException ex = assertThrows(BusinessException.class,
                () -> factory.createChatClient(p, null, null));
        String msg = ex.getMessage() == null ? "" : ex.getMessage();
        assertFalse(msg.contains("Bearer"), "异常消息不得携带 Authorization 头");
        assertFalse(msg.contains("enc::"), "异常消息不得回显密文前缀");
    }

    @Test
    @DisplayName("OLLAMA 免 Key 供应商可在离线状态下构造客户端")
    void ollamaBlankKeyConstructsOffline() {
        ModelProviderService providerService = mock(ModelProviderService.class);
        when(providerService.decryptApiKey(org.mockito.ArgumentMatchers.any())).thenReturn("");

        DynamicChatModelFactory factory = new DynamicChatModelFactory(providerService);
        AiModelProvider p = provider("OLLAMA", "http://host.docker.internal:11434", "");

        assertDoesNotThrow(() -> factory.createChatClient(p, "qwen2.5:7b", 0.7));
    }
}
