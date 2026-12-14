package com.agent.platform.service;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.entity.AiModelProvider;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;

/**
 * Dynamically constructs and pools Spring AI {@link ChatClient} instances for any configured
 * OpenAI-compatible provider (DeepSeek, DashScope Qwen, Zhipu GLM, OpenAI, local Ollama, etc.).
 *
 * Uses a bounded Caffeine cache keyed by provider endpoint, API key SHA-256 digest, model, and temperature
 * so steady-state requests reuse HTTP clients/connection pools while credential or endpoint changes
 * automatically take effect immediately without stale credentials.
 */
@Slf4j
@Component
public class DynamicChatModelFactory {

    private final ModelProviderService providerService;

    private final Cache<ClientCacheKey, ChatClient> clientCache = Caffeine.newBuilder()
            .maximumSize(128)
            .expireAfterAccess(Duration.ofMinutes(30))
            .recordStats()
            .build();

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

        ClientCacheKey cacheKey = new ClientCacheKey(
                provider.getId(),
                provider.getBaseUrl(),
                provider.getCompletionsPath(),
                sha256Short(effectiveKey),
                model,
                temp
        );

        return clientCache.get(cacheKey, k -> buildChatClient(provider, effectiveKey, model, temp));
    }

    private ChatClient buildChatClient(AiModelProvider provider, String effectiveKey, String model, double temp) {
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

        log.debug("Constructed & cached ChatClient for provider={}, model={}, temp={}", provider.getName(), model, temp);
        return ChatClient.builder(chatModel).build();
    }

    private String sha256Short(String raw) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(h).substring(0, 16);
        } catch (Exception e) {
            return String.valueOf(raw.hashCode());
        }
    }

    private record ClientCacheKey(
            Long providerId,
            String baseUrl,
            String completionsPath,
            String keyDigest,
            String model,
            double temperature
    ) {
    }
}
