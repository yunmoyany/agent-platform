package com.agent.platform.service;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.CryptoUtil;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.entity.AiModelProvider;
import com.agent.platform.mapper.ModelProviderMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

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
        String apiKey = decryptApiKey(p);
        if ((apiKey == null || apiKey.isBlank()) && !"OLLAMA".equalsIgnoreCase(p.getProviderType())) {
            throw new BusinessException(ErrorCode.MODEL_ERROR, "该供应商尚未填写 API Key");
        }
        String url = p.getBaseUrl().replaceAll("/+$", "") + p.getCompletionsPath();
        SimpleClientHttpRequestFactory f = new SimpleClientHttpRequestFactory();
        f.setConnectTimeout(6_000);
        f.setReadTimeout(15_000);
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
            throw new BusinessException(ErrorCode.MODEL_ERROR, "连通性测试失败 (" + url + "): " + e.getMessage());
        }
    }

    public AiModelProvider resolveProvider(Long userId, Long providerId) {
        if (providerId != null) {
            AiModelProvider p = providerMapper.selectById(providerId);
            if (p != null && (p.getUserId().equals(userId) || Integer.valueOf(1).equals(p.getIsSystem()))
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
                Map.of("name", "DeepSeek", "providerType", "DEEPSEEK",
                        "baseUrl", "https://api.deepseek.com",
                        "completionsPath", "/v1/chat/completions",
                        "defaultModel", "deepseek-chat",
                        "models", List.of("deepseek-chat", "deepseek-reasoner")),
                Map.of("name", "阿里云百炼 · 通义千问", "providerType", "DASHSCOPE",
                        "baseUrl", "https://dashscope.aliyuncs.com/compatible-mode/v1",
                        "completionsPath", "/chat/completions",
                        "defaultModel", "qwen-plus",
                        "models", List.of("qwen-plus", "qwen-max", "qwen-turbo", "qwen3-32b")),
                Map.of("name", "OpenAI", "providerType", "OPENAI",
                        "baseUrl", "https://api.openai.com",
                        "completionsPath", "/v1/chat/completions",
                        "defaultModel", "gpt-4o-mini",
                        "models", List.of("gpt-4o-mini", "gpt-4o", "o3-mini")),
                Map.of("name", "SiliconFlow (硅基流动)", "providerType", "SILICONFLOW",
                        "baseUrl", "https://api.siliconflow.cn/v1",
                        "completionsPath", "/chat/completions",
                        "defaultModel", "deepseek-ai/DeepSeek-V3",
                        "models", List.of("deepseek-ai/DeepSeek-V3", "Qwen/Qwen2.5-72B-Instruct")),
                Map.of("name", "智谱 GLM", "providerType", "ZHIPU",
                        "baseUrl", "https://open.bigmodel.cn/api/paas/v4",
                        "completionsPath", "/chat/completions",
                        "defaultModel", "glm-4-flash",
                        "models", List.of("glm-4-flash", "glm-4-plus", "glm-4-air")),
                Map.of("name", "本地 Ollama", "providerType", "OLLAMA",
                        "baseUrl", "http://host.docker.internal:11434",
                        "completionsPath", "/v1/chat/completions",
                        "defaultModel", "qwen2.5:7b",
                        "models", List.of("qwen2.5:7b", "deepseek-r1:7b", "llama3.1:8b")),
                Map.of("name", "自定义 OpenAI 兼容 / OneAPI 中转", "providerType", "CUSTOM",
                        "baseUrl", "https://your-api-host/v1",
                        "completionsPath", "/chat/completions",
                        "defaultModel", "gpt-4o-mini",
                        "models", List.of("gpt-4o-mini"))
        );
    }

    /**
     * Auto-discovers available model IDs from any OpenAI-compatible `/models` endpoint.
     */
    public List<String> fetchRemoteModels(String baseUrl, String apiKey) {
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "请先填写 Base URL");
        }
        String cleanBase = baseUrl.trim().replaceAll("/+$", "");
        List<String> candidateUrls = cleanBase.endsWith("/v1") || cleanBase.endsWith("/v4")
                ? List.of(cleanBase + "/models")
                : List.of(cleanBase + "/v1/models", cleanBase + "/models");

        SimpleClientHttpRequestFactory f = new SimpleClientHttpRequestFactory();
        f.setConnectTimeout(6_000);
        f.setReadTimeout(12_000);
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
        throw new BusinessException(ErrorCode.MODEL_ERROR,
                "未能从 /models 自动拉取模型列表（部分供应商不支持该接口，可手动输入模型名）: "
                        + (lastErr == null ? "无响应" : lastErr.getMessage()));
    }

    private AiModelProvider requireAccessible(Long userId, Long id, boolean write) {
        AiModelProvider p = providerMapper.selectById(id);
        if (p == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "模型供应商不存在");
        }
        if (write && !p.getUserId().equals(userId)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权修改该模型配置");
        }
        return p;
    }

    private void applyFields(AiModelProvider p, SaveProviderReq req, boolean isCreate) {
        p.setName(req.getName().trim());
        p.setProviderType(req.getProviderType() == null || req.getProviderType().isBlank()
                ? "OPENAI_COMPATIBLE" : req.getProviderType().trim().toUpperCase());
        p.setBaseUrl(req.getBaseUrl().trim().replaceAll("/+$", ""));
        String path = (req.getCompletionsPath() == null || req.getCompletionsPath().isBlank())
                ? "/v1/chat/completions" : req.getCompletionsPath().trim();
        if (!path.startsWith("/")) {
            path = "/" + path;
        }
        p.setCompletionsPath(path);
        if (req.getApiKey() != null && !req.getApiKey().isBlank()) {
            p.setApiKeyEnc(cryptoUtil.encrypt(req.getApiKey().trim()));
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
        private String name;
        private String providerType;
        private String baseUrl;
        private String completionsPath;
        private String apiKey;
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
