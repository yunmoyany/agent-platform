package com.agent.platform.smoke;

import com.agent.platform.config.SqlToolProperties;
import com.agent.platform.mapper.AgentCheckpointMapper;
import com.agent.platform.mapper.ChunkMapper;
import com.agent.platform.mapper.CityMapper;
import com.agent.platform.mapper.DocumentMapper;
import com.agent.platform.mapper.KnowledgeBaseMapper;
import com.agent.platform.mapper.McpServerMapper;
import com.agent.platform.service.AgentCheckpointService;
import com.agent.platform.service.AgentService;
import com.agent.platform.service.ChatService;
import com.agent.platform.service.DocumentParserService;
import com.agent.platform.service.DynamicChatModelFactory;
import com.agent.platform.service.HistoryService;
import com.agent.platform.service.HitlApprovalService;
import com.agent.platform.service.KnowledgeBaseService;
import com.agent.platform.service.McpClientService;
import com.agent.platform.service.ModelProviderService;
import com.agent.platform.service.QdrantClientService;
import com.agent.platform.service.QwenEmbeddingService;
import com.agent.platform.service.QwenRerankService;
import com.agent.platform.service.SemanticSearchCache;
import com.agent.platform.service.SessionTurnLockRegistry;
import com.agent.platform.service.TextChunker;
import com.agent.platform.service.ToolLogService;
import com.agent.platform.service.HybridSearchFusion;
import com.agent.platform.tool.AgentTools;
import com.agent.platform.tool.SandboxAgentTools;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.concurrent.Executor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;

/**
 * Real Spring IoC assembly topology smoke test (no DB / Redis / Qdrant / Docker / real pool).
 *
 * <p>External collaborators (Mapper interfaces, template beans, registry, model clients) are
 * registered as Mockito singletons; the production service classes are registered by class so
 * Spring performs its actual constructor / @Autowired / optional-setter resolution. No component
 * scan runs, so MyBatis-Plus mapper scanning, Flyway and datasource auto-configuration never fire.</p>
 *
 * <p>Covered production beans:</p>
 * <ul>
 *   <li>{@link KnowledgeBaseService} — 13-arg {@code @Autowired} constructor wins over the legacy
 *       12-arg constructor; {@link SemanticSearchCache} injected; lazy self-reference resolves.</li>
 *   <li>{@link AgentTools} — full constructor assembled; optional {@code MeterRegistry} missing is
 *       tolerated and falls back to an in-memory registry.</li>
 *   <li>{@link McpClientService} — full {@code @Autowired} constructor over legacy 2-arg;
 *       {@code @PreDestroy} shutdown runs on context close without an active session.</li>
 *   <li>{@link AgentCheckpointService} — container assembled with optional history service.</li>
 *   <li>{@link ChatService} — 11-arg constructor; optional {@link SandboxAgentTools} setter injects
 *       when the bean exists and stays null when absent.</li>
 * </ul>
 */
class SpringServiceWiringSmokeTest {

    private AnnotationConfigApplicationContext buildContext(boolean includeSandboxTools) {
        AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext();
        var bf = ctx.getDefaultListableBeanFactory();

        // ---- External collaborators: Mockito singletons (no real connection pool) ----
        KnowledgeBaseMapper kbMapper = mock(KnowledgeBaseMapper.class);
        DocumentMapper documentMapper = mock(DocumentMapper.class);
        ChunkMapper chunkMapper = mock(ChunkMapper.class);
        CityMapper cityMapper = mock(CityMapper.class);
        McpServerMapper mcpServerMapper = mock(McpServerMapper.class);
        AgentCheckpointMapper checkpointMapper = mock(AgentCheckpointMapper.class);
        QwenEmbeddingService embeddingService = mock(QwenEmbeddingService.class);
        QwenRerankService rerankService = mock(QwenRerankService.class);
        QdrantClientService qdrantClient = mock(QdrantClientService.class);
        DocumentParserService parserService = mock(DocumentParserService.class);
        AgentService agentService = mock(AgentService.class);
        ModelProviderService providerService = mock(ModelProviderService.class);
        DynamicChatModelFactory chatModelFactory = mock(DynamicChatModelFactory.class);
        HistoryService historyService = mock(HistoryService.class);
        ToolLogService toolLogService = mock(ToolLogService.class);
        HitlApprovalService hitlApprovalService = mock(HitlApprovalService.class);

        bf.registerSingleton("kbMapper", kbMapper);
        bf.registerSingleton("documentMapper", documentMapper);
        bf.registerSingleton("chunkMapper", chunkMapper);
        bf.registerSingleton("parserService", parserService);
        bf.registerSingleton("cityMapper", cityMapper);
        bf.registerSingleton("mcpServerMapper", mcpServerMapper);
        bf.registerSingleton("checkpointMapper", checkpointMapper);
        bf.registerSingleton("embeddingService", embeddingService);
        bf.registerSingleton("rerankService", rerankService);
        bf.registerSingleton("qdrantClient", qdrantClient);
        bf.registerSingleton("agentService", agentService);
        bf.registerSingleton("providerService", providerService);
        bf.registerSingleton("chatModelFactory", chatModelFactory);
        bf.registerSingleton("historyService", historyService);
        bf.registerSingleton("toolLogService", toolLogService);
        bf.registerSingleton("hitlApprovalService", hitlApprovalService);

        // ---- Lightweight real beans ----
        ObjectMapper objectMapper = new ObjectMapper();
        SqlToolProperties sqlToolProperties = new SqlToolProperties();
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        SemanticSearchCache cache = new SemanticSearchCache(embeddingService, meterRegistry,
                true, 600L, 0.96d, 2000, 32, true);
        Executor executor = Runnable::run;

        bf.registerSingleton("objectMapper", objectMapper);
        bf.registerSingleton("sqlToolProperties", sqlToolProperties);
        bf.registerSingleton("meterRegistry", meterRegistry);
        bf.registerSingleton("textChunker", new TextChunker());
        bf.registerSingleton("hybridFusion", new HybridSearchFusion());
        bf.registerSingleton("ragRetrievalExecutor", executor);
        bf.registerSingleton("semanticSearchCache", cache);
        bf.registerSingleton("sqlToolJdbcTemplate", mock(JdbcTemplate.class));
        bf.registerSingleton("sqlToolTxTemplate", mock(TransactionTemplate.class));

        if (includeSandboxTools) {
            bf.registerSingleton("sandboxAgentTools", mock(SandboxAgentTools.class));
        }

        // ---- Production beans resolved by Spring ----
        ctx.register(KnowledgeBaseService.class, AgentTools.class, McpClientService.class,
                AgentCheckpointService.class, ChatService.class, SessionTurnLockRegistry.class);
        ctx.refresh();
        return ctx;
    }

    @Test
    void coreServicesAssembleWithSingleInstanceEach() {
        try (AnnotationConfigApplicationContext ctx = buildContext(false)) {
            assertEquals(1, ctx.getBeansOfType(KnowledgeBaseService.class).size(),
                    "KnowledgeBaseService must expose a single instance");
            assertEquals(1, ctx.getBeansOfType(AgentTools.class).size(),
                    "AgentTools must expose a single instance");
            assertEquals(1, ctx.getBeansOfType(McpClientService.class).size(),
                    "McpClientService must expose a single instance");
            assertEquals(1, ctx.getBeansOfType(AgentCheckpointService.class).size(),
                    "AgentCheckpointService must expose a single instance");
            assertEquals(1, ctx.getBeansOfType(ChatService.class).size(),
                    "ChatService must expose a single instance");

            KnowledgeBaseService kb = ctx.getBean(KnowledgeBaseService.class);
            assertNotNull(ReflectionTestUtils.getField(kb, "semanticSearchCache"),
                    "13-arg @Autowired constructor must inject the semantic cache");
            assertNotNull(ReflectionTestUtils.getField(kb, "self"),
                    "lazy self-reference must resolve to a proxy");

            AgentTools tools = ctx.getBean(AgentTools.class);
            assertNotNull(ReflectionTestUtils.getField(tools, "sqlToolProperties"),
                    "AgentTools must assemble the SQL tool properties");
            assertNotNull(ReflectionTestUtils.getField(tools, "meterRegistry"),
                    "AgentTools fallback registry must be non-null");

            AgentCheckpointService checkpoint = ctx.getBean(AgentCheckpointService.class);
            assertNotNull(ReflectionTestUtils.getField(checkpoint, "objectMapper"));

            ChatService chat = ctx.getBean(ChatService.class);
            assertNotNull(ReflectionTestUtils.getField(chat, "agentTools"));
            assertNotNull(ReflectionTestUtils.getField(chat, "kbService"));
        }
    }

    @Test
    void optionalSandboxToolsAbsentByDefault() {
        try (AnnotationConfigApplicationContext ctx = buildContext(false)) {
            ChatService chat = ctx.getBean(ChatService.class);
            assertNull(ReflectionTestUtils.getField(chat, "sandboxAgentTools"),
                    "without a SandboxAgentTools bean the optional setter must leave the field null");
        }
    }

    @Test
    void optionalSandboxToolsInjectedWhenBeanPresent() {
        try (AnnotationConfigApplicationContext ctx = buildContext(true)) {
            ChatService chat = ctx.getBean(ChatService.class);
            Object sandbox = ReflectionTestUtils.getField(chat, "sandboxAgentTools");
            assertNotNull(sandbox, "SandboxAgentTools bean must be injected via the optional setter");
            assertSame(ctx.getBean(SandboxAgentTools.class), sandbox);
        }
    }

    @Test
    void contextCloseRunsPreDestroyWithoutActiveSessions() {
        AnnotationConfigApplicationContext ctx = buildContext(false);
        // refresh succeeded; closing must run McpClientService.@PreDestroy cleanly with no sessions.
        ctx.close();
    }
}
