package com.agent.platform.config;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import org.slf4j.MDC;
import org.springframework.beans.DirectFieldAccessor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.TaskDecorator;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.Map;

/**
 * Context propagation for the platform's manually-defined thread pools.
 *
 * <p>The executors in {@code AsyncConfig} are created as plain {@link ThreadPoolTaskExecutor}
 * beans (not by Boot's {@code TaskExecutionAutoConfiguration}), so Boot's auto-applied
 * {@link TaskDecorator} does not reach them. This configuration installs an explicit decorator
 * onto those named executors via a {@link BeanPostProcessor} that, at submission time, captures:
 * <ul>
 *     <li>the caller thread's MDC map (log correlation ids);</li>
 *     <li>the current Micrometer {@link Observation} (Micrometer parent link);</li>
 *     <li>the current OpenTelemetry {@link Context} (the active OTel span carried by the
 *     OTel SDK thread-local storage).</li>
 * </ul>
 * On the pool thread it restores the MDC and opens the captured OTel {@link Scope} before the
 * task runs; in {@code finally} it clears the observation holder, closes the scope and restores
 * the pool thread's previous MDC map. This prevents both broken parent-child span links and
 * traceId bleed between pooled tasks on thread reuse.
 *
 * <p>The existing decorator on an executor (if any) is preserved and composed before ours.
 */
@Configuration
public class TracingContextConfig {

    @Autowired(required = false)
    private ObservationRegistry observationRegistry;

    /**
     * Reusable decorator propagating MDC + Micrometer observation + OTel context across threads.
     */
    @Bean
    public TaskDecorator tracingTaskDecorator() {
        return runnable -> {
            Map<String, String> mdcSnapshot = MDC.getCopyOfContextMap();
            Observation parentObservation =
                    observationRegistry != null ? observationRegistry.getCurrentObservation() : null;
            Context otelContext = Context.current();
            return () -> {
                Map<String, String> previousMdc = MDC.getCopyOfContextMap();
                Scope scope = otelContext.makeCurrent();
                try {
                    if (mdcSnapshot != null) {
                        MDC.setContextMap(mdcSnapshot);
                    } else {
                        MDC.clear();
                    }
                    ObservationParentHolder.set(parentObservation);
                    runnable.run();
                } finally {
                    ObservationParentHolder.clear();
                    scope.close();
                    if (previousMdc != null) {
                        MDC.setContextMap(previousMdc);
                    } else {
                        MDC.clear();
                    }
                }
            };
        };
    }

    /**
     * Wires the tracing decorator onto the platform's named RAG executors without modifying
     * {@code AsyncConfig} (which is owned by another workstream).
     */
    @Bean
    public BeanPostProcessor tracingExecutorDecoratorPostProcessor() {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String beanName) {
                if (bean instanceof ThreadPoolTaskExecutor executor
                        && ("ragIngestionExecutor".equals(beanName) || "ragRetrievalExecutor".equals(beanName))) {
                    TaskDecorator existing = readExistingDecorator(executor);
                    executor.setTaskDecorator(composite(existing, tracingTaskDecorator()));
                }
                return bean;
            }
        };
    }

    @SuppressWarnings("unchecked")
    private TaskDecorator readExistingDecorator(ThreadPoolTaskExecutor executor) {
        Object value = new DirectFieldAccessor(executor).getPropertyValue("taskDecorator");
        return value instanceof TaskDecorator decorator ? decorator : null;
    }

    private TaskDecorator composite(TaskDecorator existing, TaskDecorator tracing) {
        if (existing == null) {
            return tracing;
        }
        return runnable -> tracing.decorate(existing.decorate(runnable));
    }

    /**
     * Test/container hook to inject an {@link ObservationRegistry} without going through Spring.
     */
    void setObservationRegistry(ObservationRegistry observationRegistry) {
        this.observationRegistry = observationRegistry;
    }

    /**
     * Thread-local holder for the observation captured on the caller thread, so the aspect
     * running on a pool thread can link the child span to its parent.
     */
    public static final class ObservationParentHolder {
        private static final ThreadLocal<Observation> CURRENT = new ThreadLocal<>();

        private ObservationParentHolder() {
        }

        public static void set(Observation observation) {
            if (observation != null) {
                CURRENT.set(observation);
            }
        }

        public static Observation get() {
            return CURRENT.get();
        }

        public static void clear() {
            CURRENT.remove();
        }
    }
}
