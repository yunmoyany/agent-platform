package com.agent.platform.config;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Spring AI 配置
 *
 * ChatClient 是 Spring AI 的"对话门面":所有与大模型的交互(普通对话、流式、
 * 带工具调用、带记忆)都通过它。由框架自动装配的 ChatClient.Builder 构建。
 *
 * ⚠️ 关键坑(2026-08-30 实测):
 * Spring AI 的 OpenAI 客户端默认把请求路径拼成 {base-url}/v1/chat/completions,
 * 但智谱的 OpenAI 兼容端点是 {base-url}/chat/completions(base-url 本身就是 v4)。
 * 直接配 spring.ai.openai.base-url 会请求到 /api/paas/v4/v1/chat/completions → 404!
 * 解法:自定义 OpenAiApi bean,显式指定 completionsPath = "/chat/completions"。
 * 自动配置的 OpenAiChatModel 会自动注入这个 OpenAiApi。
 */
@Configuration
public class AgentConfig {

    /** 智谱 OpenAI 兼容端点(如 https://open.bigmodel.cn/api/paas/v4),来自 application.yml */
    @Value("${spring.ai.openai.base-url}")
    private String baseUrl;

    /** API Key:优先从环境变量 GLM_API_KEY 注入(${GLM_API_KEY:} 默认空串),避免明文写进仓库 */
    @Value("${spring.ai.openai.api-key}")
    private String apiKey;

    /** 自定义 OpenAiApi Bean:把 completionsPath 修正为 /chat/completions(智谱兼容端点的真实路径),避免默认 /v1 前缀导致 404 */
    @Bean
    public OpenAiApi openAiApi() {
        return OpenAiApi.builder()
                .baseUrl(baseUrl)                  // https://open.bigmodel.cn/api/paas/v4
                .apiKey(apiKey)                    // GLM_API_KEY
                .completionsPath("/chat/completions") // 关键!默认是 /v1/chat/completions
                .build();
    }

    /** 构建全局唯一的 ChatClient(Spring AI 对话门面),由自动装配的 Builder 构建,流式/工具调用都走它 */
    @Bean
    public ChatClient chatClient(ChatClient.Builder builder) {
        return builder.build();
    }
}