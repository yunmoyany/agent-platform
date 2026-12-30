package com.agent.platform.service;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.CryptoUtil;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.common.SafeUrlValidator;
import com.agent.platform.entity.AiModelProvider;
import com.agent.platform.mapper.ModelProviderMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.util.List;
import java.util.Map;

@Slf4j
@Service
public class ModelProviderService {

    private final ModelProviderMapper providerMapper;
    private final CryptoUtil cryptoUtil;
    private final ObjectMapper objectMapper;

    public ModelProviderService(ModelProviderMapper providerMapper,
                                CryptoUtil cryptoUtil,
                                ObjectMapper objectMapper) {
        this.providerMapper = providerMapper;
        this.cryptoUtil = cryptoUtil;
        this.objectMapper = objectMapper;
    }

    public List<ProviderVO> listForUser(Long userId) {
        List<AiModelProvider> rows = providerMapper.selectList(
                Wrappers.<AiModelProvider>lambdaQuery()
                        .and(w -> w.eq(AiModelProvider::getUserId, userId).or().eq(AiModelProvider::getIsSystem, 1))
                        .orderByDesc(AiModelProvider::getIsSystem)
                        .orderByDesc(AiModelProvider::getId));
        return rows.stream().map(this::toVO).toList();
    }

    public ProviderVO create(Long userId, SaveProviderReq req) {
        AiModelProvider p = new AiModelProvider();
        p.setUserId(userId);
        applyFields(p, req, true);
        p.setIsSystem(0);
        providerMapper.insert(p);
        return toVO(p);
    }

    public ProviderVO update(Long userId, Long id, SaveProviderReq req) {
        AiModelProvider existing = requireAccessible(userId, id, true);
        applyFields(existing, req, false);
        providerMapper.updateById(existing);
        return toVO(existing);
    }

    public void delete(Long userId, Long id) {
        AiModelProvider existing = requireAccessible(userId, id, true);
        providerMapper.deleteById(existing.getId());
    }

    public Map<String, Object> testConnectivity(Long userId, Long id) {
        AiModelProvider p = requireAccessible(userId, id, false);
        // Private providers may only be tested by their owner; system (platform-shared) providers are readable to all.
        if (!Integer.valueOf(1).equals(p.getIsSystem()) && (p.getUserId() == null || !p.getUserId().equals(userId))) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权测试该模型配置");
        }
        SafeUrlValidator.validateModelBaseUrl(p.getBaseUrl(), p.getProviderType());
        String apiKey = decryptApiKey(p);
        if ((apiKey == null || apiKey.isBlank()) && !"OLLAMA".equalsIgnoreCase(p.getProviderType())) {
            throw new BusinessException(ErrorCode.MODEL_ERROR, "该供应商尚未填写 API Key");
        }
        String url = p.getBaseUrl().replaceAll("/+$", "") + p.getCompletionsPath();
        SimpleClientHttpRequestFactory f = noRedirectFactory(6_000, 15_000);
        RestClient client = RestClient.builder().requestFactory(f).build();

        long start = System.currentTimeMillis();
        try {
            Map<String, Object> payload = Map.of(
                    "model", p.getDefaultModel(),
                    "messages", List.of(Map.of("role", "user", "content", "hi")),
                    "max_tokens", 5
            );
            String resp = client.post()
                    .uri(url)
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("Authorization", "Bearer " + ((apiKey == null || apiKey.isBlank()) ? "ollama" : apiKey))
                    .body(payload)
                    .retrieve()
                    .body(String.class);
            long latencyMs = System.currentTimeMillis() - start;
            return Map.of(
                    "ok", true,
                    "provider", p.getName(),
                    "model", p.getDefaultModel(),
                    "latencyMs", latencyMs,
                    "preview", resp != null && resp.length() > 160 ? resp.substring(0, 160) + "..." : (resp == null ? "" : resp)
            );
        } catch (Exception e) {
            // 不回显目标 URL、上游响应正文或原始异常明细，避免内部主机/路径/凭证经错误消息外泄。
            log.warn("Connectivity test failed for provider {}: {}", p.getName(), e.toString());
            throw new BusinessException(ErrorCode.MODEL_ERROR,
                    "连通性测试失败：上游模型服务无响应或返回错误，请检查 Base URL 与 API Key");
        }
    }

    public AiModelProvider resolveProvider(Long userId, Long providerId) {
        if (providerId != null) {
            AiModelProvider p = providerMapper.selectById(providerId);
            if (p != null
                    && ((p.getUserId() != null && p.getUserId().equals(userId))
                            || Integer.valueOf(1).equals(p.getIsSystem()))
                    && Integer.valueOf(1).equals(p.getEnabled())) {
                return p;
            }
        }
        // Fallback: first enabled user provider, then first enabled system provider
        List<AiModelProvider> candidates = providerMapper.selectList(
                Wrappers.<AiModelProvider>lambdaQuery()
                        .eq(AiModelProvider::getEnabled, 1)
                        .and(w -> w.eq(AiModelProvider::getUserId, userId).or().eq(AiModelProvider::getIsSystem, 1))
                        .orderByAsc(AiModelProvider::getIsSystem)
                        .orderByDesc(AiModelProvider::getId));
        for (AiModelProvider p : candidates) {
            String key = decryptApiKey(p);
            if (key != null && !key.isBlank()) {
                return p;
            }
        }
        if (!candidates.isEmpty()) {
            return candidates.get(0);
        }
        throw new BusinessException(ErrorCode.MODEL_ERROR, "尚未配置可用的大模型供应商，请先前往「模型与 MCP 设置」添加 API Key");
    }

    public String decryptApiKey(AiModelProvider provider) {
        return cryptoUtil.decrypt(provider.getApiKeyEnc());
    }

    public List<Map<String, Object>> presets() {
        return List.of(
                // 国内主流厂商
                preset("DeepSeek", "DEEPSEEK", "CN", "platform.deepseek.com",
                        "https://api.deepseek.com", "/v1/chat/completions",
                        "deepseek-chat", List.of("deepseek-chat", "deepseek-reasoner")),
                preset("通义千问 · 百炼", "DASHSCOPE", "CN", "dashscope.aliyuncs.com",
                        "https://dashscope.aliyuncs.com/compatible-mode/v1", "/chat/completions",
                        "qwen-plus", List.of("qwen-plus", "qwen-max", "qwen-turbo", "qwen3-32b")),
                preset("Kimi (月之暗面)", "MOONSHOT", "CN", "platform.moonshot.cn",
                        "https://api.moonshot.cn/v1", "/chat/completions",
                        "moonshot-v1-8k", List.of("moonshot-v1-8k", "moonshot-v1-32k", "kimi-k2-0711-preview")),
                preset("火山引擎 · 豆包", "VOLCENGINE", "CN", "volcengine.com",
                        "https://ark.cn-beijing.volces.com/api/v3", "/chat/completions",
                        "doubao-1-5-pro-32k-250115", List.of("doubao-1-5-pro-32k-250115", "deepseek-r1-250120")),
                preset("智谱 GLM", "ZHIPU", "CN", "open.bigmodel.cn",
                        "https://open.bigmodel.cn/api/paas/v4", "/chat/completions",
                        "glm-4-flash", List.of("glm-4-flash", "glm-4-plus", "glm-4-air")),
                preset("MiniMax", "MINIMAX", "CN", "platform.minimaxi.com",
                        "https://api.minimax.chat/v1", "/chat/completions",
                        "MiniMax-Text-01", List.of("MiniMax-Text-01", "abab6.5s-chat")),
                preset("腾讯混元", "HUNYUAN", "CN", "cloud.tencent.com",
                        "https://api.hunyuan.cloud.tencent.com/v1", "/chat/completions",
                        "hunyuan-turbos-latest", List.of("hunyuan-turbos-latest", "hunyuan-t1-latest")),
                preset("百度千帆", "QIANFAN", "CN", "cloud.baidu.com",
                        "https://qianfan.baidubce.com/v2", "/chat/completions",
                        "ernie-4.0-turbo-8k", List.of("ernie-4.0-turbo-8k", "deepseek-v3")),
                // 国际主流厂商
                preset("OpenAI", "OPENAI", "GLOBAL", "platform.openai.com",
                        "https://api.openai.com", "/v1/chat/completions",
                        "gpt-4o-mini", List.of("gpt-4o-mini", "gpt-4o", "o3-mini")),
                preset("Google Gemini", "GEMINI", "GLOBAL", "ai.google.dev",
                        "https://generativelanguage.googleapis.com/v1beta/openai", "/chat/completions",
                        "gemini-2.5-flash", List.of("gemini-2.5-flash", "gemini-2.5-pro")),
                preset("Anthropic Claude", "ANTHROPIC", "GLOBAL", "console.anthropic.com",
                        "https://api.anthropic.com/v1", "/chat/completions",
                        "claude-3-7-sonnet-20250219", List.of("claude-3-7-sonnet-20250219", "claude-3-5-haiku-20241022")),
                // 聚合平台与本地
                preset("OpenRouter", "OPENROUTER", "PLATFORM", "openrouter.ai",
                        "https://openrouter.ai/api/v1", "/chat/completions",
                        "openai/gpt-4o-mini", List.of("openai/gpt-4o-mini", "anthropic/claude-3.7-sonnet", "deepseek/deepseek-chat")),
                preset("硅基流动 SiliconFlow", "SILICONFLOW", "PLATFORM", "siliconflow.cn",
                        "https://api.siliconflow.cn/v1", "/chat/completions",
                        "deepseek-ai/DeepSeek-V3", List.of("deepseek-ai/DeepSeek-V3", "Qwen/Qwen2.5-72B-Instruct")),
                preset("本地 Ollama", "OLLAMA", "PLATFORM", "localhost:11434 · 本地免 Key",
                        "http://host.docker.internal:11434", "/v1/chat/completions",
                        "qwen2.5:7b", List.of("qwen2.5:7b", "deepseek-r1:7b", "llama3.1:8b")),
                // 自定义
                preset("自定义 OpenAI 兼容", "CUSTOM", "CUSTOM", "任意 OpenAI 协议 / OneAPI / NewAPI 中转站",
                        "https://your-api-host/v1", "/chat/completions",
                        "gpt-4o-mini", List.of("gpt-4o-mini"))
        );
    }

    private Map<String, Object> preset(String name, String providerType, String category, String domain,
                                       String baseUrl, String completionsPath,
                                       String defaultModel, List<String> models) {
        return Map.of(
                "name", name,
                "providerType", providerType,
                "category", category,
                "domain", domain,
                "baseUrl", baseUrl,
                "completionsPath", completionsPath,
                "defaultModel", defaultModel,
                "models", models
        );
    }

    /**
     * Auto-discovers available model IDs from any OpenAI-compatible `/models` endpoint.
     */
    public List<String> fetchRemoteModels(String baseUrl, String apiKey) {
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "请先填写 Base URL");
        }
        boolean looksOllama = baseUrl.contains(":11434");
        SafeUrlValidator.validateModelBaseUrl(baseUrl, looksOllama ? "OLLAMA" : "CUSTOM");
        String cleanBase = baseUrl.trim().replaceAll("/+$", "");
        List<String> candidateUrls = cleanBase.endsWith("/v1") || cleanBase.endsWith("/v4")
                ? List.of(cleanBase + "/models")
                : List.of(cleanBase + "/v1/models", cleanBase + "/models");

        SimpleClientHttpRequestFactory f = noRedirectFactory(6_000, 12_000);
        RestClient client = RestClient.builder().requestFactory(f).build();

        Exception lastErr = null;
        for (String url : candidateUrls) {
            try {
                var req = client.get().uri(url);
                if (apiKey != null && !apiKey.isBlank()) {
                    req.header("Authorization", "Bearer " + apiKey.trim());
                }
                String body = req.retrieve().body(String.class);
                var root = objectMapper.readTree(body);
                var data = root.path("data");
                if (data.isArray()) {
                    List<String> ids = new java.util.ArrayList<>();
                    for (var n : data) {
                        String id = n.path("id").asText("");
                        if (!id.isBlank()) ids.add(id);
                    }
                    ids.sort(String::compareToIgnoreCase);
                    return ids.stream().limit(100).toList();
                }
            } catch (Exception e) {
                lastErr = e;
            }
        }
        // 不回显上游异常正文/明细，避免内部主机、路径或凭证经错误消息外泄。
        if (lastErr != null) {
            log.warn("Fetch remote models failed for baseUrl: {}", lastErr.toString());
        }
        throw new BusinessException(ErrorCode.MODEL_ERROR,
                "未能从模型列表接口拉取模型（部分供应商不支持该接口，可手动输入模型名）");
    }

    private static SimpleClientHttpRequestFactory noRedirectFactory(int connectMs, int readMs) {
        NoFollowRedirectsRequestFactory factory = new NoFollowRedirectsRequestFactory();
        factory.setConnectTimeout(connectMs);
        factory.setReadTimeout(readMs);
        return factory;
    }

    /**
     * 出站 HTTP 客户端不跟随重定向：SSRF 护栏只在初始 URL 上校验，跟随 302 会把已校验端点
     * 重定向到回环/内网目标而绕过护栏。
     */
    private static final class NoFollowRedirectsRequestFactory extends SimpleClientHttpRequestFactory {
        @Override
        protected void prepareConnection(HttpURLConnection connection, String httpMethod) throws IOException {
            super.prepareConnection(connection, httpMethod);
            connection.setInstanceFollowRedirects(false);
        }
    }

    private void validateCompletionsPath(String path) {
        if (path == null || path.isBlank() || path.length() > 128 || path.contains("..")) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "非法 completions 路径");
        }
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c < 32 || c == 127) {
                throw new BusinessException(ErrorCode.BAD_REQUEST, "completions 路径包含非法控制字符");
            }
        }
    }

    private AiModelProvider requireAccessible(Long userId, Long id, boolean write) {
        AiModelProvider p = providerMapper.selectById(id);
        if (p == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "模型供应商不存在");
        }
        if (write && (p.getUserId() == null || !p.getUserId().equals(userId))) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权修改该模型配置");
        }
        return p;
    }

    private void applyFields(AiModelProvider p, SaveProviderReq req, boolean isCreate) {
        String providerType = req.getProviderType() == null || req.getProviderType().isBlank()
                ? "OPENAI_COMPATIBLE" : req.getProviderType().trim().toUpperCase();
        String cleanBaseUrl = req.getBaseUrl().trim().replaceAll("/+$", "");
        SafeUrlValidator.validateModelBaseUrl(cleanBaseUrl, providerType);
        p.setName(req.getName().trim());
        p.setProviderType(providerType);
        p.setBaseUrl(cleanBaseUrl);
        String path = (req.getCompletionsPath() == null || req.getCompletionsPath().isBlank())
                ? "/v1/chat/completions" : req.getCompletionsPath().trim();
        if (!path.startsWith("/")) {
            path = "/" + path;
        }
        validateCompletionsPath(path);
        p.setCompletionsPath(path);
        String submittedKey = req.getApiKey();
        // 前端回传的掩码值（形如 sk-ab****wxyz / ****）视为“未修改”，不得把掩码当新密钥落库。
        boolean maskLike = submittedKey != null && submittedKey.contains("****");
        if (submittedKey != null && !submittedKey.isBlank() && !maskLike) {
            p.setApiKeyEnc(cryptoUtil.encrypt(submittedKey.trim()));
        } else if (isCreate) {
            p.setApiKeyEnc("");
        }
        p.setDefaultModel(req.getDefaultModel().trim());
        List<String> models = (req.getModels() == null || req.getModels().isEmpty())
                ? List.of(req.getDefaultModel().trim()) : req.getModels();
        try {
            p.setModelsJson(objectMapper.writeValueAsString(models));
        } catch (Exception e) {
            p.setModelsJson("[\"" + req.getDefaultModel().trim() + "\"]");
        }
        p.setEnabled(req.getEnabled() == null ? 1 : (req.getEnabled() ? 1 : 0));
    }

    private ProviderVO toVO(AiModelProvider p) {
        ProviderVO vo = new ProviderVO();
        vo.setId(p.getId());
        vo.setName(p.getName());
        vo.setProviderType(p.getProviderType());
        vo.setBaseUrl(p.getBaseUrl());
        vo.setCompletionsPath(p.getCompletionsPath());
        String rawKey = decryptApiKey(p);
        vo.setApiKeyMasked(CryptoUtil.maskSecret(rawKey));
        vo.setHasApiKey(rawKey != null && !rawKey.isBlank());
        vo.setDefaultModel(p.getDefaultModel());
        vo.setModels(parseModels(p.getModelsJson(), p.getDefaultModel()));
        vo.setSystem(Integer.valueOf(1).equals(p.getIsSystem()));
        vo.setEnabled(Integer.valueOf(1).equals(p.getEnabled()));
        return vo;
    }

    private List<String> parseModels(String json, String fallback) {
        if (json == null || json.isBlank()) {
            return List.of(fallback);
        }
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return List.of(fallback);
        }
    }

    @Data
    public static class SaveProviderReq {
        @NotBlank(message = "供应商名称不能为空")
        @Size(max = 100, message = "供应商名称最长 100 字符")
        private String name;
        private String providerType;
        @NotBlank(message = "Base URL 不能为空")
        @Size(max = 255, message = "Base URL 最长 255 字符")
        private String baseUrl;
        private String completionsPath;
        private String apiKey;
        @NotBlank(message = "默认模型名不能为空")
        @Size(max = 100, message = "默认模型名最长 100 字符")
        private String defaultModel;
        private List<String> models;
        private Boolean enabled;
    }

    @Data
    public static class ProviderVO {
        private Long id;
        private String name;
        private String providerType;
        private String baseUrl;
        private String completionsPath;
        private String apiKeyMasked;
        private boolean hasApiKey;
        private String defaultModel;
        private List<String> models;
        private boolean system;
        private boolean enabled;
    }
}
