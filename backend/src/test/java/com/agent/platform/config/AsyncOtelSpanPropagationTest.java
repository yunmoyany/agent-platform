package com.agent.platform.config;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.SpanProcessor;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Deterministic verification of the tracing TaskDecorator's OpenTelemetry context propagation onto
 * the pooled RAG executors:
 * <ul>
 *     <li>20 concurrent {@link CompletableFuture}s on a decorated pool: every child span must share
 *     the parent traceId and link back to the parent spanId.</li>
 *     <li>Reuse of a pooled thread must not leak the previous task's MDC, observation holder or
 *     active OTel span onto a later task that runs with no parent context.</li>
 * </ul>
 * Uses an in-memory {@link SpanExporter} so no collector / DB / Redis / Spring context is involved.
 */
class AsyncOtelSpanPropagationTest {

    private final ConcurrentLinkedQueue<SpanData> exported = new ConcurrentLinkedQueue<>();
    private SdkTracerProvider tracerProvider;
    private Tracer tracer;
    private ObservationRegistry registry;
    private TracingContextConfig config;
    private ThreadPoolTaskExecutor executor;

    @BeforeEach
    void setUp() {
        SpanExporter exporter = new SpanExporter() {
            @Override
            public CompletableResultCode export(Collection<SpanData> spans) {
                exported.addAll(spans);
                return CompletableResultCode.ofSuccess();
            }

            @Override
            public CompletableResultCode flush() {
                return CompletableResultCode.ofSuccess();
            }

            @Override
            public CompletableResultCode shutdown() {
                return CompletableResultCode.ofSuccess();
            }

            @Override
            public void close() {
            }
        };
        SpanProcessor processor = SimpleSpanProcessor.create(exporter);
        tracerProvider = SdkTracerProvider.builder().addSpanProcessor(processor).build();
        tracer = tracerProvider.get("test-async-otel");
        registry = ObservationRegistry.create();
        config = new TracingContextConfig();
        config.setObservationRegistry(registry);

        executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(4);
        executor.setMaxPoolSize(4);
        executor.setQueueCapacity(200);
        executor.setThreadNamePrefix("test-otel-");
        executor.initialize();
        executor.setTaskDecorator(config.tracingTaskDecorator());
    }

    @AfterEach
    void tearDown() {
        executor.shutdown();
        tracerProvider.close();
        MDC.clear();
    }

    @Test
    void childSpansInheritParentTraceIdAndParentSpanId() throws Exception {
        Observation parentObs = Observation.start("rag.search", registry);
        Observation.Scope observationScope = parentObs.openScope();
        Span parentSpan = tracer.spanBuilder("rag.search").startSpan();
        Scope parentScope = parentSpan.makeCurrent();
        MDC.put("traceId", "trace-async-parent");

        AtomicReference<String> holderObservationLinked = new AtomicReference<>();
        List<CompletableFuture<?>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < 20; i++) {
                futures.add(CompletableFuture.runAsync(() -> {
                    holderObservationLinked.set(
                            TracingContextConfig.ObservationParentHolder.get() == parentObs ? "yes" : "no");
                    Span child = tracer.spanBuilder("rag.child").startSpan();
                    try (Scope childScope = child.makeCurrent()) {
                        // TraceId must be visible on the pool thread through restored MDC/context.
                        String trace = MDC.get("traceId");
                        assertEquals("trace-async-parent", trace);
                    } finally {
                        child.end();
                    }
                }, executor));
            }
            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).get(10, TimeUnit.SECONDS);
        } finally {
            parentScope.close();
            parentSpan.end();
            observationScope.close();
            parentObs.stop();
        }

        SpanData parent = exported.stream()
                .filter(s -> "rag.search".equals(s.getName()))
                .findFirst()
                .orElseThrow();
        List<SpanData> children = exported.stream()
                .filter(s -> "rag.child".equals(s.getName()))
                .toList();

        assertEquals(20, children.size(), "all 20 child spans must be exported");
        for (SpanData child : children) {
            assertEquals(parent.getTraceId(), child.getTraceId(),
                    "child span must share the parent traceId");
            assertEquals(parent.getSpanId(), child.getParentSpanId(),
                    "child parentSpanId must equal the parent spanId");
        }
        assertEquals("yes", holderObservationLinked.get(),
                "the Micrometer parent observation must be restored on the pool thread");
    }

    @Test
    void pooledThreadDoesNotLeakPreviousTaskContext() throws Exception {
        // Single thread so round 2 deterministically reuses the round-1 thread.
        ThreadPoolTaskExecutor single = new ThreadPoolTaskExecutor();
        single.setCorePoolSize(1);
        single.setMaxPoolSize(1);
        single.setQueueCapacity(10);
        single.setThreadNamePrefix("test-otel-leak-");
        single.initialize();
        single.setTaskDecorator(config.tracingTaskDecorator());

        // Round 1: a parent observation + OTel span + MDC are active on the caller thread.
        MDC.put("traceId", "leak-X");
        Observation parentObs = Observation.start("rag.round1", registry);
        Observation.Scope observationScope = parentObs.openScope();
        Span parentSpan = tracer.spanBuilder("rag.round1").startSpan();
        Scope parentScope = parentSpan.makeCurrent();
        try {
            single.submit(() -> {
            }).get(5, TimeUnit.SECONDS);
        } finally {
            parentScope.close();
            parentSpan.end();
            observationScope.close();
            parentObs.stop();
            MDC.clear();
        }

        // Round 2: caller thread has no active context; the reused pool thread must be clean.
        AtomicReference<String> leakedMdc = new AtomicReference<>();
        AtomicReference<Observation> leakedHolder = new AtomicReference<>();
        AtomicReference<Boolean> leakedValidSpan = new AtomicReference<>();
        single.submit(() -> {
            leakedMdc.set(MDC.get("traceId"));
            leakedHolder.set(TracingContextConfig.ObservationParentHolder.get());
            leakedValidSpan.set(Span.current().getSpanContext().isValid());
        }).get(5, TimeUnit.SECONDS);

        assertNull(leakedMdc.get(), "MDC traceId must not leak from the previous round");
        assertNull(leakedHolder.get(), "observation holder must be cleared after the previous task");
        assertFalse(leakedValidSpan.get(), "no active valid OTel span must leak onto the reused thread");

        single.shutdown();
    }
}
