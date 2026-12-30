package com.agent.platform.config;

import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.beans.DirectFieldAccessor;
import org.springframework.core.task.TaskDecorator;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies that the tracing TaskDecorator propagates the caller thread's MDC onto the RAG pool
 * threads and restores (cleans) the pool thread's MDC afterward, preventing traceId bleed
 * between pooled tasks. No Spring context, DB or Redis is involved.
 */
class TracingContextPropagationTest {

    @Test
    void propagatesMdcSnapshotToPoolThreadAndClearsAfterward() throws Exception {
        TracingContextConfig config = new TracingContextConfig();
        TaskDecorator decorator = config.tracingTaskDecorator();

        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(10);
        executor.setThreadNamePrefix("test-rag-");
        executor.initialize();
        executor.setTaskDecorator(decorator);

        MDC.put("traceId", "trace-propagation-abc");
        MDC.put("otelTraceId", "4bf92f3577b34da6a3ce929d0e0e473");
        try {
            AtomicReference<String> seenTrace = new AtomicReference<>();
            AtomicReference<String> seenOtel = new AtomicReference<>();
            Future<?> first = executor.submit(() -> {
                seenTrace.set(MDC.get("traceId"));
                seenOtel.set(MDC.get("otelTraceId"));
            });
            first.get(5, TimeUnit.SECONDS);
            assertEquals("trace-propagation-abc", seenTrace.get());
            assertEquals("4bf92f3577b34da6a3ce929d0e0e473", seenOtel.get());
        } finally {
            MDC.clear();
        }

        // The pooled thread must not retain the caller's MDC after the task finished.
        AtomicReference<String> afterTrace = new AtomicReference<>();
        Future<?> second = executor.submit(() -> afterTrace.set(MDC.get("traceId")));
        second.get(5, TimeUnit.SECONDS);
        assertNull(afterTrace.get(), "pool thread MDC must be restored to its previous (empty) state");

        executor.shutdown();
    }

    @Test
    void postProcessorWiresTracingDecoratorOnlyOntoNamedRagExecutors() {
        TracingContextConfig config = new TracingContextConfig();
        var bpp = config.tracingExecutorDecoratorPostProcessor();

        ThreadPoolTaskExecutor ingestion = new ThreadPoolTaskExecutor();
        ThreadPoolTaskExecutor retrieval = new ThreadPoolTaskExecutor();
        ThreadPoolTaskExecutor other = new ThreadPoolTaskExecutor();

        bpp.postProcessAfterInitialization(ingestion, "ragIngestionExecutor");
        bpp.postProcessAfterInitialization(retrieval, "ragRetrievalExecutor");
        bpp.postProcessAfterInitialization(other, "someOtherExecutor");

        assertNotNull(readDecorator(ingestion), "ragIngestionExecutor must carry the tracing decorator");
        assertNotNull(readDecorator(retrieval), "ragRetrievalExecutor must carry the tracing decorator");
        assertNull(readDecorator(other), "unrelated executor must not be touched");
    }

    private static TaskDecorator readDecorator(ThreadPoolTaskExecutor executor) {
        Object value = new DirectFieldAccessor(executor).getPropertyValue("taskDecorator");
        return value instanceof TaskDecorator decorator ? decorator : null;
    }
}
