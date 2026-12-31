package com.agent.platform.bootsmoke;

import com.agent.platform.AgentPlatformApplication;
import com.agent.platform.common.CryptoUtil;
import com.agent.platform.common.GlobalExceptionHandler;
import com.agent.platform.common.RateLimitFilter;
import com.agent.platform.common.ReadonlyGrantInitializer;
import com.agent.platform.common.TraceIdFilter;
import com.agent.platform.config.BootstrapDataInitializer;
import com.agent.platform.config.SemanticCacheProperties;
import com.agent.platform.config.SqlToolProperties;
import com.agent.platform.config.SqlToolDataSourceConfig;
import com.agent.platform.service.sandbox.SandboxProperties;
import com.agent.platform.controller.AgentCheckpointController;
import com.agent.platform.controller.AgentController;
import com.agent.platform.controller.ApprovalController;
import com.agent.platform.controller.AuthController;
import com.agent.platform.controller.BuiltinMcpController;
import com.agent.platform.controller.ChatController;
import com.agent.platform.controller.EvalController;
import com.agent.platform.controller.HealthController;
import com.agent.platform.controller.KbController;
import com.agent.platform.controller.LogController;
import com.agent.platform.controller.McpServerController;
import com.agent.platform.controller.ModelProviderController;
import com.agent.platform.controller.SandboxController;
import com.agent.platform.controller.SessionController;
import com.agent.platform.entity.AiAgent;
import com.agent.platform.entity.SysUser;
import com.agent.platform.mapper.AgentCheckpointMapper;
import com.agent.platform.mapper.AgentMapper;
import com.agent.platform.mapper.ApprovalRequestMapper;
import com.agent.platform.mapper.ChunkMapper;
import com.agent.platform.mapper.CityMapper;
import com.agent.platform.mapper.DocumentMapper;
import com.agent.platform.mapper.EvalCaseMapper;
import com.agent.platform.mapper.EvalDatasetMapper;
import com.agent.platform.mapper.EvalRunMapper;
import com.agent.platform.mapper.KnowledgeBaseMapper;
import com.agent.platform.mapper.McpServerMapper;
import com.agent.platform.mapper.MessageMapper;
import com.agent.platform.mapper.ModelProviderMapper;
import com.agent.platform.mapper.SessionMapper;
import com.agent.platform.mapper.ToolLogMapper;
import com.agent.platform.mapper.UserMapper;
import com.agent.platform.security.JwtAuthFilter;
import com.agent.platform.security.JwtUtil;
import com.agent.platform.security.SecurityConfig;
import com.agent.platform.service.AgentCheckpointService;
import com.agent.platform.service.AgentService;
import com.agent.platform.service.AuthService;
import com.agent.platform.service.ChatService;
import com.agent.platform.service.DocumentParserService;
import com.agent.platform.service.DynamicChatModelFactory;
import com.agent.platform.service.HistoryService;
import com.agent.platform.service.HitlApprovalService;
import com.agent.platform.service.HybridSearchFusion;
import com.agent.platform.service.KbDocumentRecoveryRunner;
import com.agent.platform.service.KnowledgeBaseService;
import com.agent.platform.service.McpClientService;
import com.agent.platform.service.ModelProviderService;
import com.agent.platform.service.QdrantClientService;
import com.agent.platform.service.QwenEmbeddingService;
import com.agent.platform.service.QwenRerankService;
import com.agent.platform.service.RagEvalService;
import com.agent.platform.service.SemanticSearchCache;
import com.agent.platform.service.SessionTurnLockRegistry;
import com.agent.platform.service.TextChunker;
import com.agent.platform.service.ToolLogService;
import com.agent.platform.service.observability.AgentTracingAspect;
import com.agent.platform.service.sandbox.SandboxExecutionService;
import com.agent.platform.tool.AgentTools;
import com.agent.platform.tool.SandboxAgentTools;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryRegistry;
import io.swagger.v3.oas.models.OpenAPI;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.cors.CorsConfigurationSource;

import javax.sql.DataSource;
import java.util.List;
import java.util.concurrent.Executor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Full-context startup wiring smoke test — the regression guard for the production crash where a
 * custom {@code sqlToolDataSource} bean made Boot's {@code DataSourceAutoConfiguration} back off,
 * leaving the container with a self-referencing datasource cycle at startup.
 *
 * <p>Unlike {@code SqlToolDataSourceWiringContextTest} (an isolated auto-configuration slice), this
 * test boots the <b>real</b> {@link AgentPlatformApplication} through {@code @SpringBootTest}: full
 * component scan, all {@code @Configuration} classes, every auto-configuration, all
 * {@code @ConfigurationProperties} binders, {@code @Value} resolution, {@code @MapperScan}, security
 * filter chain, AOP/scheduling, and the real {@code ApplicationRunner}s (which actually execute
 * against the primary datasource). Any of the following "explodes at startup" defects fails the
 * context refresh and therefore this test:</p>
 * <ul>
 *   <li>bean definition cycles / {@code BeanCurrentlyInCreationException} (Spring 6 forbids
 *       circular references by default) — e.g. {@code sqlToolDataSource} self-injecting;</li>
 *   <li>missing explicit primary {@code dataSource} (auto-config backs off once any
 *       {@code DataSource} bean exists) or wrong primary/read-only binding;</li>
 *   <li>{@code NoUniqueBeanDefinitionException} / {@code UnsatisfiedDependencyException} from a
 *       missing {@code @Qualifier} or a constructor dependency without a bean;</li>
 *   <li>unresolvable {@code @Value} placeholders or {@code @ConfigurationProperties} binding
 *       failures;</li>
 *   <li>missing MyBatis mapper beans ({@code @MapperScan} regression).</li>
 * </ul>
 *
 * <p><b>No external infrastructure is required</b>: the primary datasource is an in-memory H2
 * database running in MySQL compatibility mode with a small smoke schema; Flyway is disabled (its
 * migrations are MySQL-8-only); Redis points at a closed local port (Lettuce connects lazily and the
 * pub/sub listener retries in the background without blocking refresh); Qdrant / embedding / rerank
 * / LLM clients are plain {@code RestClient}s built with static URLs and are never contacted at
 * startup; the Docker sandbox is disabled by default. The context is served on a mock servlet
 * environment, so no port is bound.</p>
 *
 * <p><b>JVM isolation ({@code @DirtiesContext(AFTER_CLASS)})</b>: Spring Boot's
 * {@code OpenTelemetryEventPublisherBeansApplicationListener} (registered in
 * {@code spring.factories}) installs a JVM-global wrapper on OTel's {@code ContextStorage} the
 * first time any {@code SpringApplication} starts. While a context with an OTel {@code EventPublisher}
 * is still <em>open</em>, that wrapper mirrors the active span into SLF4J MDC on every
 * {@code Span#makeCurrent()} — which would corrupt unrelated unit tests in the same surefire JVM
 * that drive a raw {@code SdkTracerProvider} and assert on MDC (e.g.
 * {@code AsyncOtelSpanPropagationTest}). Closing this context right after the class runs
 * unregisters its event publishers, so the wrapper becomes a pure pass-through again.</p>
 */
@SpringBootTest(
        classes = AgentPlatformApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {
                // ---- Primary business datasource: in-memory H2 in MySQL mode (no network) ----
                "spring.datasource.url=jdbc:h2:mem:startup_smoke_primary;MODE=MySQL;DB_CLOSE_DELAY=-1",
                "spring.datasource.driver-class-name=org.h2.Driver",
                "spring.datasource.username=agent",
                "spring.datasource.password=smoke-primary-pass",
                "spring.datasource.hikari.maximum-pool-size=4",
                "spring.datasource.hikari.minimum-idle=1",
                // Flyway migrations are MySQL-8 specific; create only the smoke tables instead.
                "spring.flyway.enabled=false",
                "spring.sql.init.mode=always",
                "spring.sql.init.schema-locations=classpath:bootsmoke/schema-h2.sql",
                // ---- Redis: closed local port, lazy connect; nothing is contacted at refresh ----
                "spring.data.redis.host=127.0.0.1",
                "spring.data.redis.port=1",
                "spring.data.redis.password=",
                "spring.data.redis.timeout=200ms",
                // ---- Dedicated read-only SQL-tool datasource (the config that triggered the bug) ----
                "app.sql-tool.enabled=true",
                "app.sql-tool.datasource.url=jdbc:h2:mem:startup_smoke_readonly;MODE=MySQL;DB_CLOSE_DELAY=-1",
                "app.sql-tool.datasource.driver-class-name=org.h2.Driver",
                "app.sql-tool.datasource.username=agent_readonly",
                "app.sql-tool.datasource.password=smoke-readonly-pass",
                "app.sql-tool.datasource.read-only=true",
                // ---- Keep background behaviour deterministic / quiet ----
                "app.checkpoint.enabled=false",
                "app.bootstrap.demo-admin-enabled=true",
                "app.bootstrap.admin-initial-password=",
                "app.bootstrap.glm-api-key=",
                "app.bootstrap.deepseek-api-key=",
                "app.bootstrap.openai-api-key=",
                "app.bootstrap.dashscope-chat-api-key=",
                "app.embedding.api-key=",
                "app.rerank.enabled=false",
                "app.sandbox.enabled=false",
                "management.tracing.enabled=false",
                "management.otlp.tracing.export.enabled=false"
        })
@ActiveProfiles("smoke")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class StartupWiringSmokeTest {

    @Autowired
    private ApplicationContext context;

    @Autowired
    private ConfigurableListableBeanFactory beanFactory;

    /**
     * {@code RedisPubSubConfig#hitlRedisListenerContainer} is the ONLY bean in the application that
     * opens a network socket synchronously during {@code SmartLifecycle#start()} (it subscribes to a
     * Redis Pub/Sub channel and fails the refresh with {@code RedisConnectionFailureException} when
     * Redis is unreachable). Redis is an external dependency that must not be required by a unit
     * smoke test, so just this listener container is replaced by a no-op mock (its {@code
     * isAutoStartup()} returns false). Everything else — including the real {@code
     * RedisConnectionFactory}/{@code StringRedisTemplate} auto-configuration — stays untouched.
     */
    @MockitoBean
    private RedisMessageListenerContainer hitlRedisListenerContainer;

    // ------------------------------------------------------------------ datasource topology

    @Test
    void contextRefreshesWithExplicitPrimaryDatasourceAndSeparateReadonlyPool() {
        assertThat(context).isNotNull();
        assertThat(beanFactory.getBeanDefinition("dataSource").isPrimary())
                .as("explicit @Primary dataSource bean definition (Boot auto-config backs off once any DataSource bean exists)")
                .isTrue();
        assertThat(beanFactory.containsBeanDefinition("sqlToolDataSource")).isTrue();
        // Both datasource beans must exist as distinct definitions; only the business one is primary.
        assertThat(beanFactory.getBeanNamesForType(DataSource.class))
                .contains("dataSource", "sqlToolDataSource");

        DataSource primary = context.getBean("dataSource", DataSource.class);
        DataSource readonly = context.getBean("sqlToolDataSource", DataSource.class);

        assertThat(context.getBean(DataSource.class))
                .as("by-type DataSource injection must resolve to the primary business pool")
                .isSameAs(primary);
        assertThat(readonly)
                .as("sqlToolDataSource must never resolve to the primary datasource in dedicated mode")
                .isNotSameAs(primary);

        assertThat(primary).isInstanceOf(HikariDataSource.class);
        HikariDataSource primaryHikari = (HikariDataSource) primary;
        assertThat(primaryHikari.getJdbcUrl()).contains("startup_smoke_primary");
        assertThat(primaryHikari.getUsername()).isEqualTo("agent");

        assertThat(readonly).isInstanceOf(HikariDataSource.class);
        HikariDataSource readonlyHikari = (HikariDataSource) readonly;
        assertThat(readonlyHikari.getJdbcUrl()).contains("startup_smoke_readonly");
        assertThat(readonlyHikari.getUsername()).isEqualTo("agent_readonly");
        assertThat(readonlyHikari.isReadOnly()).isTrue();
        assertThat(readonlyHikari.getPoolName()).isEqualTo("sql-tool-readonly-pool");
    }

    @Test
    void mybatisJdbcAndTransactionManagerAllBindToPrimaryDatasource() {
        DataSource primary = context.getBean("dataSource", DataSource.class);
        DataSource readonly = context.getBean("sqlToolDataSource", DataSource.class);

        SqlSessionFactory sqlSessionFactory = context.getBean(SqlSessionFactory.class);
        assertThat(sqlSessionFactory.getConfiguration().getEnvironment().getDataSource())
                .as("MyBatis SqlSessionFactory must run on the primary datasource")
                .isSameAs(primary);

        SqlSessionTemplate sqlSessionTemplate = context.getBean(SqlSessionTemplate.class);
        assertThat(sqlSessionTemplate.getSqlSessionFactory()).isSameAs(sqlSessionFactory);

        JdbcTemplate jdbcTemplate = context.getBean(JdbcTemplate.class);
        assertThat(context.getBean("jdbcTemplate", JdbcTemplate.class)).isSameAs(jdbcTemplate);
        assertThat(jdbcTemplate.getDataSource())
                .as("primary JdbcTemplate (used by HealthController/BuiltinMcpController/ReadonlyGrantInitializer) must bind to primary")
                .isSameAs(primary);

        PlatformTransactionManager txManager = context.getBean(PlatformTransactionManager.class);
        assertThat(txManager).isInstanceOf(DataSourceTransactionManager.class);
        assertThat(((DataSourceTransactionManager) txManager).getDataSource())
                .as("@Transactional proxies must use the primary datasource's transaction manager")
                .isSameAs(primary);

        // Boot's TransactionAutoConfiguration#transactionTemplate backs off via
        // @ConditionalOnMissingBean(TransactionOperations) because sqlToolTxTemplate exists.
        // SqlToolDataSourceConfig explicitly re-declares the @Primary business transactionTemplate
        // so by-type injection never silently picks up the read-only REQUIRES_NEW SQL-tool template.
        TransactionTemplate primaryTxTemplate = context.getBean(TransactionTemplate.class);
        assertThat(primaryTxTemplate)
                .as("by-type TransactionTemplate injection must resolve to the primary business template")
                .isSameAs(context.getBean("transactionTemplate", TransactionTemplate.class))
                .isSameAs(context.getBean(TransactionOperations.class))
                .isNotSameAs(context.getBean("sqlToolTxTemplate", TransactionTemplate.class));
        assertThat(beanFactory.getBeanDefinition("transactionTemplate").isPrimary()).isTrue();
        assertThat(beanFactory.getBeanDefinition("sqlToolTxTemplate").isPrimary()).isFalse();
        assertThat(primaryTxTemplate.isReadOnly()).isFalse();
        assertThat(primaryTxTemplate.getPropagationBehavior())
                .isEqualTo(TransactionDefinition.PROPAGATION_REQUIRED);
        Object primaryTxManager = ReflectionTestUtils.getField(primaryTxTemplate, "transactionManager");
        assertThat(primaryTxManager)
                .as("primary transactionTemplate must bind to the container's transactionManager")
                .isSameAs(txManager);
        assertThat(((DataSourceTransactionManager) primaryTxManager).getDataSource()).isSameAs(primary);
        assertThat(beanFactory.getBeanNamesForType(TransactionTemplate.class))
                .containsExactlyInAnyOrder("transactionTemplate", "sqlToolTxTemplate");

        JdbcTemplate sqlToolJdbcTemplate = context.getBean("sqlToolJdbcTemplate", JdbcTemplate.class);
        assertThat(sqlToolJdbcTemplate.getDataSource()).isSameAs(readonly);

        TransactionTemplate sqlToolTxTemplate = context.getBean("sqlToolTxTemplate", TransactionTemplate.class);
        Object sqlToolTxManager = ReflectionTestUtils.getField(sqlToolTxTemplate, "transactionManager");
        assertThat(sqlToolTxManager).isInstanceOf(DataSourceTransactionManager.class)
                .isNotSameAs(txManager);
        assertThat(((DataSourceTransactionManager) sqlToolTxManager).getDataSource()).isSameAs(readonly);
        assertThat(sqlToolTxTemplate.isReadOnly()).isTrue();
        assertThat(sqlToolTxTemplate.getPropagationBehavior()).isEqualTo(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        // The @Qualifier on AgentTools' constructor must have selected the SQL-tool template (not the
        // @Primary business one, and not failed with NoUniqueBeanDefinitionException).
        assertThat(ReflectionTestUtils.getField(context.getBean(AgentTools.class), "readOnlyTxTemplate"))
                .isSameAs(sqlToolTxTemplate);
        // The SQL tool's local tx manager must not leak as a top-level PlatformTransactionManager bean.
        assertThat(beanFactory.getBeanNamesForType(DataSourceTransactionManager.class))
                .containsExactly("transactionManager");
    }

    // ------------------------------------------------------------------ configuration binding

    @Test
    void configurationPropertiesAndValuePlaceholdersResolve() {
        SqlToolProperties sqlTool = context.getBean(SqlToolProperties.class);
        assertThat(sqlTool.isEnabled()).isTrue();
        assertThat(sqlTool.getQueryTimeoutSeconds()).isEqualTo(5);
        assertThat(sqlTool.getAllowedTables()).isNotEmpty();
        assertThat(sqlTool.getDatasource().getUsername()).isEqualTo("agent_readonly");
        assertThat(sqlTool.getDatasource().getDriverClassName()).isEqualTo("org.h2.Driver");
        assertThat(sqlTool.getDatasource().getMaximumPoolSize()).isEqualTo(4);
        assertThat(sqlTool.getDatasource().isReadOnly()).isTrue();

        SemanticCacheProperties semanticCache = context.getBean(SemanticCacheProperties.class);
        assertThat(semanticCache.isEnabled()).isTrue();
        assertThat(semanticCache.getTtlSeconds()).isEqualTo(600L);
        assertThat(semanticCache.getSimilarityThreshold()).isEqualTo(0.96d);
        assertThat(semanticCache.getMaxEntries()).isEqualTo(2000);

        SandboxProperties sandbox = context.getBean(SandboxProperties.class);
        assertThat(sandbox.isEnabled()).isFalse();
        assertThat(sandbox.getImage()).isEqualTo("python:3.12-alpine");
        assertThat(sandbox.getMaxConcurrentContainers()).isEqualTo(4);

        DataSourceProperties dsProps = context.getBean(DataSourceProperties.class);
        assertThat(dsProps.getUrl()).contains("startup_smoke_primary");
        assertThat(dsProps.getDriverClassName()).isEqualTo("org.h2.Driver");

        // @Value("${app.version:2.8.0}") on OpenApiConfig
        assertThat(context.getBean(OpenAPI.class).getInfo().getVersion()).isEqualTo("2.8.0");

        // @Value constructor injection on CryptoUtil actually works end to end.
        CryptoUtil cryptoUtil = context.getBean(CryptoUtil.class);
        String cipher = cryptoUtil.encrypt("smoke-secret");
        assertThat(cipher).startsWith("enc::");
        assertThat(cryptoUtil.decrypt(cipher)).isEqualTo("smoke-secret");

        assertThat(context.getBean(JwtUtil.class)).isNotNull();
        assertThat(ReflectionTestUtils.getField(context.getBean(BootstrapDataInitializer.class), "demoAdminEnabled"))
                .isEqualTo(true);
    }

    // ------------------------------------------------------------------ mapper scan

    @Test
    void allMyBatisMappersAreScannedAndInjectable() {
        List<Class<?>> mappers = List.of(
                AgentCheckpointMapper.class, AgentMapper.class, ApprovalRequestMapper.class,
                ChunkMapper.class, CityMapper.class, DocumentMapper.class, EvalCaseMapper.class,
                EvalDatasetMapper.class, EvalRunMapper.class, KnowledgeBaseMapper.class,
                McpServerMapper.class, MessageMapper.class, ModelProviderMapper.class,
                SessionMapper.class, ToolLogMapper.class, UserMapper.class);
        for (Class<?> mapper : mappers) {
            assertThat(context.getBean(mapper))
                    .as("@MapperScan must register mapper %s", mapper.getSimpleName())
                    .isNotNull();
            assertThat(beanFactory.getBeanNamesForType(mapper))
                    .as("exactly one bean for mapper %s", mapper.getSimpleName())
                    .hasSize(1);
        }
    }

    // ------------------------------------------------------------------ full bean graph presence

    @Test
    void controllersServicesFiltersAndSecurityInfrastructureAreWired() {
        List<Class<?>> controllers = List.of(
                AgentCheckpointController.class, AgentController.class, ApprovalController.class,
                AuthController.class, BuiltinMcpController.class, ChatController.class,
                EvalController.class, HealthController.class, KbController.class, LogController.class,
                McpServerController.class, ModelProviderController.class, SandboxController.class,
                SessionController.class);
        for (Class<?> controller : controllers) {
            assertThat(context.getBean(controller)).as("controller %s", controller.getSimpleName()).isNotNull();
        }

        List<Class<?>> services = List.of(
                AgentCheckpointService.class, AgentService.class, AuthService.class, ChatService.class,
                DocumentParserService.class, DynamicChatModelFactory.class, HistoryService.class,
                HitlApprovalService.class, HybridSearchFusion.class, KnowledgeBaseService.class,
                McpClientService.class, ModelProviderService.class, QdrantClientService.class,
                QwenEmbeddingService.class, QwenRerankService.class, RagEvalService.class,
                SemanticSearchCache.class, SessionTurnLockRegistry.class, TextChunker.class,
                ToolLogService.class, SandboxExecutionService.class, AgentTools.class, SandboxAgentTools.class,
                AgentTracingAspect.class, KbDocumentRecoveryRunner.class, ReadonlyGrantInitializer.class);
        for (Class<?> service : services) {
            assertThat(context.getBean(service)).as("service/tool %s", service.getSimpleName()).isNotNull();
        }

        assertThat(context.getBean(JwtAuthFilter.class)).isNotNull();
        assertThat(context.getBean(RateLimitFilter.class)).isNotNull();
        assertThat(context.getBean(TraceIdFilter.class)).isNotNull();
        assertThat(context.getBean(GlobalExceptionHandler.class)).isNotNull();
        assertThat(context.getBean(SecurityConfig.class)).isNotNull();
        assertThat(context.getBean(SecurityFilterChain.class)).isNotNull();
        // Two CorsConfigurationSource beans exist (ours + Spring MVC's mvcHandlerMappingIntrospector),
        // so the by-name lookup is the supported contract for security CORS.
        assertThat(context.getBean("corsConfigurationSource", CorsConfigurationSource.class)).isNotNull();
        assertThat(context.getBean(PasswordEncoder.class)).isNotNull();
        assertThat(context.getBean(ObjectMapper.class)).isNotNull();
        // Filter chain built from the two custom filters (JwtAuthFilter + RateLimitFilter) without
        // NoUniqueBeanDefinitionException / missing-bean errors.
        assertThat(context.getBean("securityFilterChain")).isNotNull();
        assertThat(context.getBeansOfType(SqlToolDataSourceConfig.class)).hasSize(1);
    }

    // ------------------------------------------------------------------ real startup runners

    @Test
    void applicationRunnersExecuteAgainstPrimaryDatasource() {
        // BootstrapDataInitializer (real ApplicationRunner) ran during SpringApplication#run and
        // persisted through the MyBatis mappers on the primary datasource.
        UserMapper userMapper = context.getBean(UserMapper.class);
        SysUser admin = userMapper.selectOne(Wrappers.<SysUser>lambdaQuery().eq(SysUser::getUsername, "admin"));
        assertThat(admin).as("bootstrap seeder must create the admin user").isNotNull();
        assertThat(admin.getRole()).isEqualTo("ADMIN");
        assertThat(admin.getPasswordHash()).startsWith("$2");

        AgentMapper agentMapper = context.getBean(AgentMapper.class);
        Long builtinAgents = agentMapper.selectCount(Wrappers.<AiAgent>lambdaQuery().eq(AiAgent::getIsBuiltin, 1));
        assertThat(builtinAgents).isEqualTo(3L);

        JdbcTemplate jdbcTemplate = context.getBean(JdbcTemplate.class);
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM ai_knowledge_base", Integer.class)).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM ai_mcp_server", Integer.class)).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM ai_model_provider", Integer.class)).isZero();

        // KbDocumentRecoveryRunner ran cleanly (no stuck documents); the smoke schema has the table.
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM ai_document", Integer.class)).isZero();

        // Seeding must have landed in the PRIMARY database only: the dedicated read-only pool points
        // at a different (empty) H2 database, so the business tables do not exist there.
        JdbcTemplate sqlToolJdbcTemplate = context.getBean("sqlToolJdbcTemplate", JdbcTemplate.class);
        assertThatThrownBy(() -> sqlToolJdbcTemplate.queryForObject("SELECT COUNT(*) FROM sys_user", Integer.class))
                .as("read-only SQL-tool pool must be physically isolated from the primary business database")
                .isInstanceOf(DataAccessException.class);
    }

    // ------------------------------------------------------------------ infra beans

    @Test
    void resilienceAsyncSchedulingAndRedisListenerInfrastructureIsWired() {
        CircuitBreakerRegistry cbRegistry = context.getBean(CircuitBreakerRegistry.class);
        CircuitBreaker rerankBreaker = context.getBean("qwenRerankCircuitBreaker", CircuitBreaker.class);
        assertThat(cbRegistry.getAllCircuitBreakers()).contains(rerankBreaker);

        RetryRegistry retryRegistry = context.getBean(RetryRegistry.class);
        Retry embeddingRetry = context.getBean("qwenEmbeddingRetry", Retry.class);
        assertThat(retryRegistry.getAllRetries()).contains(embeddingRetry);

        // Optional @Qualifier-annotated constructor collaborators were injected, not left null.
        QwenRerankService rerankService = context.getBean(QwenRerankService.class);
        assertThat(ReflectionTestUtils.getField(rerankService, "circuitBreaker")).isSameAs(rerankBreaker);
        QwenEmbeddingService embeddingService = context.getBean(QwenEmbeddingService.class);
        assertThat(ReflectionTestUtils.getField(embeddingService, "embeddingRetry")).isSameAs(embeddingRetry);

        assertThat(context.getBean("ragIngestionExecutor", Executor.class)).isNotNull();
        assertThat(context.getBean("ragRetrievalExecutor", Executor.class)).isNotNull();
        assertThat(context.getBean(ScheduledAnnotationBeanPostProcessor.class)).isNotNull();

        // RedisPubSubConfig's listener container bean is present in the graph (replaced by a mock
        // because a live Redis server is an external dependency — see the @MockitoBean javadoc).
        assertThat(context.getBean(RedisMessageListenerContainer.class)).isSameAs(hitlRedisListenerContainer);
    }
}
