package com.agent.platform.service;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.entity.AiModelProvider;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.stereotype.Component;

/**
 * Dynamically constructs a Spring AI ChatClient for any configured OpenAI-compatible provider
 * (Zhipu GLM, DeepSeek, DashScope Qwen, OpenAI, local Ollama, etc.).
 */
@Slf4j
@Component
public class DynamicChatModelFactory {

    private final ModelProviderService providerService;

    public DynamicChatModelFactory(ModelProviderService providerService) {
        this.providerService = providerService;
    }

    public ChatClient createChatClient(AiModelProvider provider, String modelOverride, Double temperature) {
        String apiKey = providerService.decryptApiKey(provider);
        if ((apiKey == null || apiKey.isBlank()) && !"OLLAMA".equalsIgnoreCase(provider.getProviderType())) {
            throw new BusinessException(ErrorCode.MODEL_ERROR,
                    "模型供应商 [" + provider.getName() + "] 未配置 API Key，请前往「模型设置」页面填写");
        }
        String effectiveKey = (apiKey == null || apiKey.isBlank()) ? "ollama" : apiKey;
        String model = (modelOverride != null && !modelOverride.isBlank())
                ? modelOverride : provider.getDefaultModel();
        double temp = (temperature != null) ? temperature : 0.7;

        OpenAiApi openAiApi = OpenAiApi.builder()
                .baseUrl(provider.getBaseUrl())
                .apiKey(effectiveKey)
                .completionsPath(provider.getCompletionsPath())
                .build();

        OpenAiChatOptions options = OpenAiChatOptions.builder()
                .model(model)
                .temperature(temp)
                .streamUsage(true)
                .build();

        OpenAiChatModel chatModel = OpenAiChatModel.builder()
                .openAiApi(openAiApi)
                .defaultOptions(options)
                .build();

        return ChatClient.builder(chatModel).build();
    }
}
