package com.agent.platform.config;

import com.agent.platform.common.CryptoUtil;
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
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

/**
 * Idempotent bootstrap seeder:
 *   1. Default demo user (admin / admin123)
 *   2. Default model providers from env vars
 *   3. Default Knowledge Base & Built-in MCP Server (Streamable HTTP)
 *   4. Built-in Agents with real tools (Web Search, Controlled Text-to-SQL, HITL approval policy, RAG)
 */
@Slf4j
@Component
public class BootstrapDataInitializer implements ApplicationRunner {

    private final UserMapper userMapper;
    private final ModelProviderMapper providerMapper;
    private final AgentMapper agentMapper;
    private final KnowledgeBaseMapper kbMapper;
    private final McpServerMapper mcpServerMapper;
    private final PasswordEncoder passwordEncoder;
    private final CryptoUtil cryptoUtil;

    @Value("${server.port:8083}")
    private int serverPort;

    @Value("${app.bootstrap.glm-api-key:}")
    private String glmApiKey;

    @Value("${app.bootstrap.deepseek-api-key:}")
    private String deepseekApiKey;

    @Value("${app.bootstrap.openai-api-key:}")
    private String openaiApiKey;

    @Value("${app.bootstrap.dashscope-chat-api-key:}")
    private String dashscopeChatApiKey;

    /** Master switch for seeding the demo admin account (set false in production). */
    @Value("${app.bootstrap.demo-admin-enabled:true}")
    private boolean demoAdminEnabled = true;

    /** Initial admin password injected via config/env; empty means fall back to the default demo password. */
    @Value("${app.bootstrap.admin-initial-password:}")
    private String adminInitialPassword;

    public BootstrapDataInitializer(UserMapper userMapper,
                                    ModelProviderMapper providerMapper,
                                    AgentMapper agentMapper,
                                    KnowledgeBaseMapper kbMapper,
                                    McpServerMapper mcpServerMapper,
                                    PasswordEncoder passwordEncoder,
                                    CryptoUtil cryptoUtil) {
        this.userMapper = userMapper;
        this.providerMapper = providerMapper;
        this.agentMapper = agentMapper;
        this.kbMapper = kbMapper;
        this.mcpServerMapper = mcpServerMapper;
        this.passwordEncoder = passwordEncoder;
        this.cryptoUtil = cryptoUtil;
    }

    @Override
    public void run(ApplicationArguments args) {
        SysUser admin = ensureDemoAdmin();
        AiModelProvider primaryProvider = ensureDefaultProviders(admin.getId());
        AiKnowledgeBase defaultKb = ensureDefaultKb(admin.getId());
        AiMcpServer builtinMcp = ensureBuiltinMcp(admin.getId());
        ensureBuiltinAgents(admin.getId(), primaryProvider, defaultKb, builtinMcp);
    }

    private SysUser ensureDemoAdmin() {
        SysUser admin = userMapper.selectOne(Wrappers.<SysUser>lambdaQuery().eq(SysUser::getUsername, "admin"));
        if (admin == null) {
            if (!demoAdminEnabled) {
                throw new IllegalStateException("演示管理员账号播种已禁用（app.bootstrap.demo-admin-enabled=false），但数据库中不存在 admin 用户");
            }
            String initialPassword = (adminInitialPassword == null || adminInitialPassword.isBlank())
                    ? "admin123" : adminInitialPassword;
            admin = new SysUser();
            admin.setUsername("admin");
            admin.setPasswordHash(passwordEncoder.encode(initialPassword));
            admin.setNickname("平台管理员");
            admin.setRole("ADMIN");
            userMapper.insert(admin);
            if (initialPassword.equals("admin123")) {
                log.warn("【安全告警】使用默认演示密码 admin123 播种管理员账号；生产环境请通过 ADMIN_INITIAL_PASSWORD / "
                        + "app.bootstrap.admin-initial-password 注入强密码，并关闭 app.bootstrap.demo-admin-enabled");
            } else {
                log.info("Bootstrapped admin user with configured initial password");
            }
        }
        return admin;
    }

    private AiModelProvider ensureDefaultProviders(Long adminId) {
        AiModelProvider primary = null;
        if (glmApiKey != null && !glmApiKey.isBlank()) {
            primary = upsertSystemProvider(adminId, "智谱 GLM", "ZHIPU",
                    "https://open.bigmodel.cn/api/paas/v4", "/chat/completions",
                    glmApiKey, "glm-4-flash", "[\"glm-4-flash\",\"glm-4-plus\",\"glm-4-air\"]");
        }
        if (deepseekApiKey != null && !deepseekApiKey.isBlank()) {
            AiModelProvider ds = upsertSystemProvider(adminId, "DeepSeek", "DEEPSEEK",
                    "https://api.deepseek.com", "/v1/chat/completions",
                    deepseekApiKey, "deepseek-chat", "[\"deepseek-chat\",\"deepseek-reasoner\"]");
            if (primary == null) primary = ds;
        }
        if (dashscopeChatApiKey != null && !dashscopeChatApiKey.isBlank()) {
            AiModelProvider qw = upsertSystemProvider(adminId, "通义千问 (DashScope)", "DASHSCOPE",
                    "https://dashscope.aliyuncs.com/compatible-mode/v1", "/chat/completions",
                    dashscopeChatApiKey, "qwen-plus", "[\"qwen-turbo\",\"qwen-plus\",\"qwen-max\"]");
            if (primary == null) primary = qw;
        }
        if (openaiApiKey != null && !openaiApiKey.isBlank()) {
            AiModelProvider oa = upsertSystemProvider(adminId, "OpenAI", "OPENAI",
                    "https://api.openai.com", "/v1/chat/completions",
                    openaiApiKey, "gpt-4o-mini", "[\"gpt-4o-mini\",\"gpt-4o\"]");
            if (primary == null) primary = oa;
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

    private AiMcpServer ensureBuiltinMcp(Long adminId) {
        String endpoint = "http://127.0.0.1:" + serverPort + "/api/mcp-builtin/rpc";
        AiMcpServer mcp = mcpServerMapper.selectOne(
                Wrappers.<AiMcpServer>lambdaQuery()
                        .eq(AiMcpServer::getUserId, adminId)
                        .eq(AiMcpServer::getEndpointUrl, endpoint));
        if (mcp == null) {
            mcp = new AiMcpServer();
            mcp.setUserId(adminId);
            mcp.setName("平台内置运维 MCP");
            mcp.setDescription("标准 MCP Streamable HTTP 演示服务，提供平台运行指标与知识库资产盘点工具");
            mcp.setTransportType("STREAMABLE_HTTP");
            mcp.setEndpointUrl(endpoint);
            mcp.setHeadersJson("{}");
            mcp.setEnabled(1);
            mcp.setLastSyncStatus("UNCHECKED");
            mcpServerMapper.insert(mcp);
            log.info("Bootstrapped built-in MCP Server: {}", endpoint);
        }
        return mcp;
    }

    private void ensureBuiltinAgents(Long adminId, AiModelProvider provider,
                                     AiKnowledgeBase defaultKb, AiMcpServer builtinMcp) {
        Long cnt = agentMapper.selectCount(Wrappers.<AiAgent>lambdaQuery().eq(AiAgent::getIsBuiltin, 1));
        if (cnt != null && cnt > 0) return;

        Long providerId = provider == null ? null : provider.getId();
        String defaultModel = provider == null ? "" : provider.getDefaultModel();
        String kbJson = defaultKb == null ? "[]" : "[" + defaultKb.getId() + "]";
        String mcpJson = builtinMcp == null ? "[]" : "[" + builtinMcp.getId() + "]";

        insertAgent(adminId, "全能智能助手", "Sparkles",
                "集成联网搜索、受控只读 Text-to-SQL（HITL 人工审批）、安全计算、内置 MCP 与混合 RAG 检索",
                "你是 Agent Platform 的全能智能助手。回答结构清晰、严谨客观；需要实时信息时调用 webSearch，需要分析平台数据时先调用 inspectAnalyticsTables 再调用 executeReadOnlySql，涉及内部文档时调用 searchKnowledgeBase 并注明来源。",
                providerId, defaultModel, 0.7,
                "[\"getCurrentTime\",\"calculate\",\"webSearch\",\"inspectAnalyticsTables\",\"executeReadOnlySql\",\"getWeather\",\"searchKnowledgeBase\"]",
                "[\"executeReadOnlySql\"]",
                mcpJson, kbJson);

        insertAgent(adminId, "知识库问答专家", "BookOpen",
                "专注千问 v4 + Qdrant RRF 混合检索与溯源问答，拒绝幻觉编造",
                "你是严谨的企业知识库问答专家。回答前务必先调用 searchKnowledgeBase 检索相关文档片段，回答必须忠实于检索结果并注明来源文件名；未命中时明确告知用户。",
                providerId, defaultModel, 0.3,
                "[\"searchKnowledgeBase\"]",
                "[]",
                "[]", kbJson);

        insertAgent(adminId, "Text-to-SQL 数据分析助手", "Cpu",
                "受控只读 SQL 分析 + 安全数值计算，执行 SQL 前自动触发 HITL 人工确认卡片",
                "你是严谨的数据分析助手。分析平台统计数据时，先调用 inspectAnalyticsTables 确认白名单表和字段，再编写标准只读 SELECT SQL 调用 executeReadOnlySql（需经人工审批后执行），涉及复杂运算调用 calculate。",
                providerId, defaultModel, 0.2,
                "[\"getCurrentTime\",\"calculate\",\"inspectAnalyticsTables\",\"executeReadOnlySql\",\"queryCityInfo\"]",
                "[\"executeReadOnlySql\"]",
                mcpJson, "[]");
        log.info("Bootstrapped 3 built-in Agents");
    }

    private void insertAgent(Long adminId, String name, String avatar, String desc, String prompt,
                             Long providerId, String model, double temp,
                             String toolsJson, String approvalToolsJson, String mcpJson, String kbJson) {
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
        a.setApprovalToolsJson(approvalToolsJson);
        a.setMcpServerIdsJson(mcpJson);
        a.setKbIdsJson(kbJson);
        a.setRagTopK(5);
        a.setRagThreshold(0.35);
        a.setIsBuiltin(1);
        agentMapper.insert(a);
    }
}
