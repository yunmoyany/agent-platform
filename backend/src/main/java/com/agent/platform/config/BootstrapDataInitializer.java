package com.agent.platform.config;

import com.agent.platform.common.CryptoUtil;
import com.agent.platform.entity.AiAgent;
import com.agent.platform.entity.AiKnowledgeBase;
import com.agent.platform.entity.AiModelProvider;
import com.agent.platform.entity.SysUser;
import com.agent.platform.mapper.AgentMapper;
import com.agent.platform.mapper.KnowledgeBaseMapper;
import com.agent.platform.mapper.ModelProviderMapper;
import com.agent.platform.mapper.UserMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

/**
 * Idempotent bootstrap seeder:
 *   1. Creates default demo user (admin / admin123)
 *   2. Registers default model providers from env vars if configured
 *   3. Creates a default Knowledge Base & 3 built-in Agents so the platform is ready immediately on first login
 */
@Slf4j
@Component
public class BootstrapDataInitializer implements ApplicationRunner {

    private final UserMapper userMapper;
    private final ModelProviderMapper providerMapper;
    private final AgentMapper agentMapper;
    private final KnowledgeBaseMapper kbMapper;
    private final PasswordEncoder passwordEncoder;
    private final CryptoUtil cryptoUtil;

    @Value("${app.bootstrap.glm-api-key:}")
    private String glmApiKey;

    @Value("${app.bootstrap.deepseek-api-key:}")
    private String deepseekApiKey;

    @Value("${app.bootstrap.openai-api-key:}")
    private String openaiApiKey;

    @Value("${app.bootstrap.dashscope-chat-api-key:}")
    private String dashscopeChatApiKey;

    public BootstrapDataInitializer(UserMapper userMapper,
                                    ModelProviderMapper providerMapper,
                                    AgentMapper agentMapper,
                                    KnowledgeBaseMapper kbMapper,
                                    PasswordEncoder passwordEncoder,
                                    CryptoUtil cryptoUtil) {
        this.userMapper = userMapper;
        this.providerMapper = providerMapper;
        this.agentMapper = agentMapper;
        this.kbMapper = kbMapper;
        this.passwordEncoder = passwordEncoder;
        this.cryptoUtil = cryptoUtil;
    }

    @Override
    public void run(ApplicationArguments args) {
        SysUser admin = ensureDemoAdmin();
        AiModelProvider primaryProvider = ensureDefaultProviders(admin.getId());
        AiKnowledgeBase defaultKb = ensureDefaultKb(admin.getId());
        ensureBuiltinAgents(admin.getId(), primaryProvider, defaultKb);
    }

    private SysUser ensureDemoAdmin() {
        SysUser admin = userMapper.selectOne(Wrappers.<SysUser>lambdaQuery().eq(SysUser::getUsername, "admin"));
        if (admin == null) {
            admin = new SysUser();
            admin.setUsername("admin");
            admin.setPasswordHash(passwordEncoder.encode("admin123"));
            admin.setNickname("平台管理员");
            admin.setRole("ADMIN");
            userMapper.insert(admin);
            log.info("Bootstrapped default demo user: admin / admin123");
        }
        return admin;
    }

    private AiModelProvider ensureDefaultProviders(Long adminId) {
        AiModelProvider primary = upsertSystemProvider(adminId, "智谱 GLM", "ZHIPU",
                "https://open.bigmodel.cn/api/paas/v4", "/chat/completions",
                glmApiKey, "glm-4-flash", "[\"glm-4-flash\",\"glm-4-plus\",\"glm-4-air\"]");

        if (deepseekApiKey != null && !deepseekApiKey.isBlank()) {
            AiModelProvider ds = upsertSystemProvider(adminId, "DeepSeek", "DEEPSEEK",
                    "https://api.deepseek.com", "/v1/chat/completions",
                    deepseekApiKey, "deepseek-chat", "[\"deepseek-chat\",\"deepseek-reasoner\"]");
            if (glmApiKey == null || glmApiKey.isBlank()) primary = ds;
        }
        if (dashscopeChatApiKey != null && !dashscopeChatApiKey.isBlank()) {
            AiModelProvider qw = upsertSystemProvider(adminId, "通义千问 (DashScope)", "DASHSCOPE",
                    "https://dashscope.aliyuncs.com/compatible-mode/v1", "/chat/completions",
                    dashscopeChatApiKey, "qwen-plus", "[\"qwen-turbo\",\"qwen-plus\",\"qwen-max\"]");
            if ((glmApiKey == null || glmApiKey.isBlank()) && (deepseekApiKey == null || deepseekApiKey.isBlank())) {
                primary = qw;
            }
        }
        if (openaiApiKey != null && !openaiApiKey.isBlank()) {
            upsertSystemProvider(adminId, "OpenAI", "OPENAI",
                    "https://api.openai.com", "/v1/chat/completions",
                    openaiApiKey, "gpt-4o-mini", "[\"gpt-4o-mini\",\"gpt-4o\"]");
        }
        return primary;
    }

    private AiModelProvider upsertSystemProvider(Long adminId, String name, String type,
                                                 String baseUrl, String path, String rawKey,
                                                 String defaultModel, String modelsJson) {
        AiModelProvider existing = providerMapper.selectOne(
                Wrappers.<AiModelProvider>lambdaQuery()
                        .eq(AiModelProvider::getIsSystem, 1)
                        .eq(AiModelProvider::getProviderType, type));
        if (existing != null) {
            if (rawKey != null && !rawKey.isBlank() && (existing.getApiKeyEnc() == null || existing.getApiKeyEnc().isBlank())) {
                existing.setApiKeyEnc(cryptoUtil.encrypt(rawKey.trim()));
                providerMapper.updateById(existing);
            }
            return existing;
        }
        AiModelProvider p = new AiModelProvider();
        p.setUserId(adminId);
        p.setName(name);
        p.setProviderType(type);
        p.setBaseUrl(baseUrl);
        p.setCompletionsPath(path);
        p.setApiKeyEnc((rawKey != null && !rawKey.isBlank()) ? cryptoUtil.encrypt(rawKey.trim()) : "");
        p.setDefaultModel(defaultModel);
        p.setModelsJson(modelsJson);
        p.setIsSystem(1);
        p.setEnabled(1);
        providerMapper.insert(p);
        return p;
    }

    private AiKnowledgeBase ensureDefaultKb(Long adminId) {
        AiKnowledgeBase kb = kbMapper.selectOne(
                Wrappers.<AiKnowledgeBase>lambdaQuery()
                        .eq(AiKnowledgeBase::getUserId, adminId)
                        .orderByAsc(AiKnowledgeBase::getId)
                        .last("LIMIT 1"));
        if (kb == null) {
            kb = new AiKnowledgeBase();
            kb.setUserId(adminId);
            kb.setName("默认技术知识库");
            kb.setDescription("支持上传 PDF / DOCX / Markdown / TXT 文档，自动走千问 text-embedding-v4 向量化与 Qdrant 混合检索");
            kb.setChunkSize(450);
            kb.setChunkOverlap(80);
            kb.setDocCount(0);
            kbMapper.insert(kb);
        }
        return kb;
    }

    private void ensureBuiltinAgents(Long adminId, AiModelProvider provider, AiKnowledgeBase defaultKb) {
        Long cnt = agentMapper.selectCount(Wrappers.<AiAgent>lambdaQuery().eq(AiAgent::getIsBuiltin, 1));
        if (cnt != null && cnt > 0) return;

        Long providerId = provider == null ? null : provider.getId();
        String defaultModel = provider == null ? "glm-4-flash" : provider.getDefaultModel();
        String kbJson = defaultKb == null ? "[]" : "[" + defaultKb.getId() + "]";

        insertAgent(adminId, "全能智能助手", "Sparkles",
                "集成时间、安全计算、城市数据库、实时天气与混合知识库检索的全能 ReAct 智能体",
                "你是 Agent Platform 的全能智能助手。回答问题要结构清晰、准确客观；遇到实时时间、数学计算、城市数据、实时天气或知识库相关问题时，请主动调用对应工具并在回答中引用结果。",
                providerId, defaultModel, 0.7,
                "[\"getCurrentTime\",\"calculate\",\"queryCityInfo\",\"getWeather\",\"searchKnowledgeBase\"]",
                kbJson);

        insertAgent(adminId, "知识库问答专家", "BookOpen",
                "专注 RAG 混合检索与溯源问答，优先依据已上传文档作答，拒绝幻觉编造",
                "你是严谨的企业知识库问答专家。回答任何业务或技术问题前，务必先调用 searchKnowledgeBase 检索相关文档片段。回答必须忠实于检索结果，并注明来源文件名；如果知识库未命中，请明确告知用户。",
                providerId, defaultModel, 0.3,
                "[\"searchKnowledgeBase\"]",
                kbJson);

        insertAgent(adminId, "数据与计算助手", "Cpu",
                "专注安全数值计算、城市库查询与实时天气分析",
                "你是严谨的数据与计算分析助手。涉及数学公式计算时必须调用 calculate 工具确保零心算误差；涉及城市人口或天气时调用 queryCityInfo 与 getWeather 工具。",
                providerId, defaultModel, 0.2,
                "[\"getCurrentTime\",\"calculate\",\"queryCityInfo\",\"getWeather\"]",
                "[]");
        log.info("Bootstrapped 3 built-in Agents");
    }

    private void insertAgent(Long adminId, String name, String avatar, String desc, String prompt,
                             Long providerId, String model, double temp, String toolsJson, String kbJson) {
        AiAgent a = new AiAgent();
        a.setUserId(adminId);
        a.setName(name);
        a.setAvatar(avatar);
        a.setDescription(desc);
        a.setSystemPrompt(prompt);
        a.setProviderId(providerId);
        a.setModelName(model);
        a.setTemperature(temp);
        a.setMaxHistory(20);
        a.setEnabledToolsJson(toolsJson);
        a.setMcpServerIdsJson("[]");
        a.setKbIdsJson(kbJson);
        a.setRagTopK(5);
        a.setRagThreshold(0.35);
        a.setIsBuiltin(1);
        agentMapper.insert(a);
    }
}
