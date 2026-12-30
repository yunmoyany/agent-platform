package com.agent.platform.service.observability;

import com.agent.platform.dto.ChatRequest;
import com.agent.platform.entity.AiModelProvider;
import com.agent.platform.mapper.ChunkMapper;
import com.agent.platform.mapper.DocumentMapper;
import com.agent.platform.mapper.KnowledgeBaseMapper;
import com.agent.platform.service.DocumentParserService;
import com.agent.platform.service.HybridSearchFusion;
import com.agent.platform.service.KnowledgeBaseService;
import com.agent.platform.service.QdrantClientService;
import com.agent.platform.service.QwenEmbeddingService;
import com.agent.platform.service.QwenRerankService;
import com.agent.platform.service.TextChunker;
import io.micrometer.common.KeyValue;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import org.aspectj.lang.ProceedingJoinPoint;
import org.junit.jupiter.api.Test;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.ai.chat.client.ChatClient;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executor;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Verifies the {@link AgentTracingAspect} creates correctly-named observations with low-cardinality
 * tags, stops them on success, attaches errors on failure, and preserves the original return value
 * (including the Reactor {@code Flux} contract). No DB/Redis/network is touched.
 */
class AgentTracingAspectTest {

    private final ObservationRegistry registry = ObservationRegistry.create();
    private final CapturingHandler handler = new CapturingHandler();
    private final AgentTracingAspect aspect = new AgentTracingAspect(registry);

    AgentTracingAspectTest() {
        registry.observationConfig().observationHandler(handler);
    }

    @Test
    void ragSearchRecordsNameModeAndResultCount() throws Throwable {
        ProceedingJoinPoint pjp = joinPoint(
                new Object[]{7L, List.of(1L, 2L), "query", 5, 0.35, "HYBRID_RERANK"},
                List.of(hit(), hit()));

        Object result = aspect.aroundRagSearch(pjp);

        assertEquals(2, ((List<?>) result).size());
        assertEquals(1, handler.started.size());
        Observation.Context ctx = handler.started.get(0);
        assertEquals("rag.search", ctx.getName());
        assertEquals("HYBRID_RERANK", tag(ctx, "mode"));
        assertEquals("2", tag(ctx, "result.count"));
        assertEquals(1, handler.stopped.size());
    }

    @Test
    void embeddingRecordsInputAndVectorCounts() throws Throwable {
        ProceedingJoinPoint pjp = joinPoint(
                new Object[]{"hello world"},
                List.of(List.of(0.1, 0.2), List.of(0.3, 0.4)));

        aspect.aroundEmbedding(pjp);

        Observation.Context ctx = onlyStarted();
        assertEquals("llm.embedding", ctx.getName());
        assertEquals("1", tag(ctx, "input.count"));
        assertEquals("2", tag(ctx, "vector.count"));
    }

    @Test
    void rerankRecordsCandidateAndResultCounts() throws Throwable {
        ProceedingJoinPoint pjp = joinPoint(
                new Object[]{"q", List.of(hit()), 5},
                List.of(hit()));

        aspect.aroundRerank(pjp);

        Observation.Context ctx = onlyStarted();
        assertEquals("rag.rerank", ctx.getName());
        assertEquals("1", tag(ctx, "candidate.count"));
        assertEquals("1", tag(ctx, "result.count"));
    }

    @Test
    void chatClientBuildRecordsProviderTags() throws Throwable {
        AiModelProvider provider = new AiModelProvider();
        provider.setId(3L);
        provider.setProviderType("DASHSCOPE");
        ProceedingJoinPoint pjp = joinPoint(
                new Object[]{provider, "qwen", 0.7},
                mock(ChatClient.class));

        aspect.aroundChatClientBuild(pjp);

        Observation.Context ctx = onlyStarted();
        assertEquals("llm.client.build", ctx.getName());
        assertEquals("3", tag(ctx, "providerId"));
        assertEquals("DASHSCOPE", tag(ctx, "providerType"));
    }

    @Test
    void exceptionIsRecordedAsErrorAndRethrown() throws Throwable {
        RuntimeException boom = new RuntimeException("boom-upstream");
        ProceedingJoinPoint pjp = mock(ProceedingJoinPoint.class);
        when(pjp.getArgs()).thenReturn(new Object[]{7L, List.of(1L), "query", 5, 0.35, "VECTOR"});
        when(pjp.proceed()).thenThrow(boom);

        RuntimeException ex = assertThrows(RuntimeException.class, () -> aspect.aroundRagSearch(pjp));
        assertSame(boom, ex);
        assertEquals(1, handler.errors.size());
        assertSame(boom, handler.errors.get(0).getError());
        assertEquals(1, handler.stopped.size());
    }

    @Test
    void chatStreamFluxObservationStopsOnCompletionAndPreservesFlux() throws Throwable {
        ChatRequest req = new ChatRequest();
        req.setAgentId(9L);
        req.setModelName("glm-4.5");
        ProceedingJoinPoint pjp = joinPoint(
                new Object[]{7L, req},
                reactor.core.publisher.Flux.just("a", "b"));

        Object result = aspect.aroundChatStream(pjp);
        assertTrue(result instanceof reactor.core.publisher.Flux);
        List<?> collected = ((reactor.core.publisher.Flux<?>) result).collectList().block();

        assertEquals(2, collected.size());
        Observation.Context ctx = onlyStarted();
        assertEquals("agent.chat.turn", ctx.getName());
        assertEquals("9", tag(ctx, "agentId"));
        assertEquals("glm-4.5", tag(ctx, "model"));
        assertEquals(1, handler.stopped.size());
    }

    @Test
    void aspectJProxyInterceptsRealKnowledgeBaseSearch() {
        KnowledgeBaseService target = new KnowledgeBaseService(
                mock(KnowledgeBaseMapper.class), mock(DocumentMapper.class), mock(ChunkMapper.class),
                mock(DocumentParserService.class), new TextChunker(),
                mock(QwenEmbeddingService.class), mock(QwenRerankService.class),
                mock(QdrantClientService.class), new HybridSearchFusion(),
                new SimpleMeterRegistry(), (Executor) Runnable::run, null);

        AspectJProxyFactory factory = new AspectJProxyFactory(target);
        factory.addAspect(aspect);
        KnowledgeBaseService proxy = factory.getProxy();

        // Blank query hits the early-return branch, so no collaborator is invoked; the aspect
        // must still intercept and record the rag.search observation.
        List<HybridSearchFusion.FusedHit> result =
                proxy.search(7L, List.of(), "   ", 5, 0.35, "HYBRID_RERANK");

        assertTrue(result.isEmpty());
        assertEquals(1, handler.started.size());
        assertEquals("rag.search", handler.started.get(0).getName());
    }

    // ------------------------------ helpers ------------------------------

    private Observation.Context onlyStarted() {
        assertEquals(1, handler.started.size());
        return handler.started.get(0);
    }

    private static String tag(Observation.Context ctx, String key) {
        KeyValue kv = ctx.getLowCardinalityKeyValue(key);
        return kv == null ? null : kv.getValue();
    }

    private static ProceedingJoinPoint joinPoint(Object[] args, Object proceedResult) throws Throwable {
        ProceedingJoinPoint pjp = mock(ProceedingJoinPoint.class);
        when(pjp.getArgs()).thenReturn(args);
        when(pjp.proceed()).thenReturn(proceedResult);
        return pjp;
    }

    private static HybridSearchFusion.FusedHit hit() {
        return new HybridSearchFusion.FusedHit(1L, 1L, "doc.md", 0, "chunk", 0.9, 0.1, "vector");
    }

    static final class CapturingHandler implements ObservationHandler<Observation.Context> {
        final List<Observation.Context> started = Collections.synchronizedList(new ArrayList<>());
        final List<Observation.Context> stopped = Collections.synchronizedList(new ArrayList<>());
        final List<Observation.Context> errors = Collections.synchronizedList(new ArrayList<>());

        @Override
        public boolean supportsContext(Observation.Context context) {
            return true;
        }

        @Override
        public void onStart(Observation.Context context) {
            started.add(context);
        }

        @Override
        public void onStop(Observation.Context context) {
            stopped.add(context);
        }

        @Override
        public void onError(Observation.Context context) {
            errors.add(context);
        }
    }
}
