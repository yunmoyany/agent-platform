package com.agent.platform.service.observability;

import com.agent.platform.config.TracingContextConfig;
import com.agent.platform.dto.ChatRequest;
import com.agent.platform.entity.AiModelProvider;
import com.agent.platform.service.DynamicChatModelFactory;
import com.agent.platform.service.KnowledgeBaseService;
import com.agent.platform.service.QwenEmbeddingService;
import com.agent.platform.service.QwenRerankService;
import com.agent.platform.service.ChatService;
import io.micrometer.common.KeyValue;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.annotation.Pointcut;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

import java.util.Collection;

/**
 * Zero-source-change business span instrumentation.
 *
 * <p>All spans are created through the platform's {@link ObservationRegistry}; the Micrometer OTel
 * bridge translates them into OpenTelemetry spans when tracing is enabled. Only low-cardinality
 * tags (method/result counts/model identifiers) are recorded — prompt content, API keys and
 * full query text are never attached to a span (privacy / cardinality safety).
 *
 * <p>Spans instrumented:
 * <ul>
 *     <li>{@code agent.chat.turn} — {@link ChatService#chatStream} (Flux lifecycle-aware: the
 *     observation is stopped on complete/error/cancel of the returned stream, not at assembly)</li>
 *     <li>{@code rag.search} — {@link KnowledgeBaseService#search}</li>
 *     <li>{@code llm.embedding} — {@link QwenEmbeddingService#embedQuery} / {@link QwenEmbeddingService#embedBatch}</li>
 *     <li>{@code rag.rerank} — {@link QwenRerankService#rerank}</li>
 *     <li>{@code llm.client.build} — {@link DynamicChatModelFactory#createChatClient}</li>
 * </ul>
 */
@Aspect
@Component
public class AgentTracingAspect {

    private final ObservationRegistry observationRegistry;

    public AgentTracingAspect(ObservationRegistry observationRegistry) {
        this.observationRegistry = observationRegistry;
    }

    private ObservationRegistry registry() {
        return observationRegistry != null ? observationRegistry : ObservationRegistry.create();
    }

    // ------------------------------ Pointcuts ------------------------------

    @Pointcut("execution(* com.agent.platform.service.ChatService.chatStream(..))")
    void chatStreamPointcut() {
    }

    @Pointcut("execution(* com.agent.platform.service.KnowledgeBaseService.search(..))")
    void ragSearchPointcut() {
    }

    @Pointcut("execution(* com.agent.platform.service.QwenEmbeddingService.embedQuery(..)) || "
            + "execution(* com.agent.platform.service.QwenEmbeddingService.embedBatch(..))")
    void embeddingPointcut() {
    }

    @Pointcut("execution(* com.agent.platform.service.QwenRerankService.rerank(..))")
    void rerankPointcut() {
    }

    @Pointcut("execution(* com.agent.platform.service.DynamicChatModelFactory.createChatClient(..))")
    void chatClientBuildPointcut() {
    }

    // ------------------------------ Advices ------------------------------

    @Around("chatStreamPointcut()")
    public Object aroundChatStream(ProceedingJoinPoint pjp) throws Throwable {
        Object[] args = pjp.getArgs();
        ChatRequest req = (args != null && args.length >= 2 && args[1] instanceof ChatRequest cr) ? cr : null;
        Observation obs = start("agent.chat.turn");
        if (req != null) {
            tag(obs, "agentId", req.getAgentId() == null ? null : String.valueOf(req.getAgentId()));
            tag(obs, "model", req.getModelName());
        }
        try {
            Object result = pjp.proceed();
            if (result instanceof Flux<?> flux) {
                // Measure the real end-to-end stream lifetime: stop when the stream completes,
                // errors out, or is cancelled by the SSE client. The Flux contract and cancel
                // propagation are preserved untouched.
                return Flux.defer(() -> flux
                        .doOnError(obs::error)
                        .doFinally(ignored -> obs.stop()));
            }
            obs.stop();
            return result;
        } catch (Throwable t) {
            obs.error(t).stop();
            throw t;
        }
    }

    @Around("ragSearchPointcut()")
    public Object aroundRagSearch(ProceedingJoinPoint pjp) throws Throwable {
        Object[] args = pjp.getArgs();
        String mode = (args != null && args.length >= 6 && args[5] instanceof String m) ? m : null;
        Observation obs = start("rag.search");
        tag(obs, "mode", mode);
        return wrapSynchronous(pjp, obs, result -> tag(obs, "result.count", sizeOf(result)));
    }

    @Around("embeddingPointcut()")
    public Object aroundEmbedding(ProceedingJoinPoint pjp) throws Throwable {
        Observation obs = start("llm.embedding");
        Object[] args = pjp.getArgs();
        if (args != null && args.length >= 1) {
            tag(obs, "input.count", inputCount(args[0]));
        }
        return wrapSynchronous(pjp, obs, result -> tag(obs, "vector.count", sizeOf(result)));
    }

    @Around("rerankPointcut()")
    public Object aroundRerank(ProceedingJoinPoint pjp) throws Throwable {
        Object[] args = pjp.getArgs();
        Observation obs = start("rag.rerank");
        if (args != null && args.length >= 2) {
            tag(obs, "candidate.count", sizeOf(args[1]));
        }
        return wrapSynchronous(pjp, obs, result -> tag(obs, "result.count", sizeOf(result)));
    }

    @Around("chatClientBuildPointcut()")
    public Object aroundChatClientBuild(ProceedingJoinPoint pjp) throws Throwable {
        Object[] args = pjp.getArgs();
        Observation obs = start("llm.client.build");
        if (args != null && args.length >= 1 && args[0] instanceof AiModelProvider provider) {
            tag(obs, "providerId", provider.getId() == null ? null : String.valueOf(provider.getId()));
            tag(obs, "providerType", provider.getProviderType());
        }
        return wrapSynchronous(pjp, obs, result -> {
            // no high-cardinality result tag: ChatClient is a cached pooled handle
        });
    }

    // ------------------------------ Helpers ------------------------------

    private Object wrapSynchronous(ProceedingJoinPoint pjp, Observation obs, ResultPostProcessor post) throws Throwable {
        try {
            Object result = pjp.proceed();
            post.accept(result);
            obs.stop();
            return result;
        } catch (Throwable t) {
            obs.error(t).stop();
            throw t;
        }
    }

    private Observation start(String name) {
        Observation obs = Observation.start(name, registry());
        Observation parent = TracingContextConfig.ObservationParentHolder.get();
        if (parent != null) {
            obs.parentObservation(parent);
        }
        return obs;
    }

    private static void tag(Observation obs, String key, String value) {
        if (value != null && !value.isBlank()) {
            obs.getContext().addLowCardinalityKeyValue(KeyValue.of(key, value));
        }
    }

    private static String sizeOf(Object value) {
        if (value instanceof Collection<?> collection) {
            return String.valueOf(collection.size());
        }
        if (value instanceof Object[] array) {
            return String.valueOf(array.length);
        }
        return null;
    }

    private static String inputCount(Object value) {
        String sized = sizeOf(value);
        return sized != null ? sized : (value != null ? "1" : null);
    }

    @FunctionalInterface
    private interface ResultPostProcessor {
        void accept(Object result);
    }
}
