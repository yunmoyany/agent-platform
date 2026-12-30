package com.agent.platform.config;

import io.micrometer.context.ContextRegistry;
import io.micrometer.context.integration.Slf4jThreadLocalAccessor;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.core.io.ClassPathResource;
import org.yaml.snakeyaml.Yaml;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Hooks;
import reactor.core.scheduler.Schedulers;

import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Verifies the Reactor side of async tracing:
 * <ul>
 *     <li>{@code application.yml} opts Reactor into automatic context propagation ({@code auto}),
 *     which switches on {@link Hooks#enableAutomaticContextPropagation()}.</li>
 *     <li>With the automatic hook on and the MDC accessor registered (as Boot does in production),
 *     an MDC value propagates across a {@code subscribeOn(boundedElastic)} scheduler switch.</li>
 * </ul>
 * No DB / Redis / Spring context is involved.
 */
class ReactorContextPropagationTest {

    @Test
    void applicationYmlEnablesReactorContextPropagationAuto() throws Exception {
        Map<String, Object> yml = new Yaml().load(new ClassPathResource("application.yml").getInputStream());
        @SuppressWarnings("unchecked")
        Map<String, Object> spring = (Map<String, Object>) yml.get("spring");
        @SuppressWarnings("unchecked")
        Map<String, Object> reactor = (Map<String, Object>) spring.get("reactor");
        assertEquals("auto", reactor.get("context-propagation"),
                "spring.reactor.context-propagation must be auto to enable the Reactor hook");
    }

    @Test
    void mdcPropagatesAcrossSubscribeOnBoundedElastic() {
        // Production registration is performed by Spring Boot's observation autoconfiguration;
        // mirror it here so the automatic hook knows how to snapshot/restore the MDC map.
        ContextRegistry.getInstance().registerThreadLocalAccessor(new Slf4jThreadLocalAccessor());
        Hooks.enableAutomaticContextPropagation();

        AtomicReference<String> seen = new AtomicReference<>();
        MDC.put("traceId", "reactor-X");
        try {
            Flux.just("token")
                    .subscribeOn(Schedulers.boundedElastic())
                    .doOnNext(value -> seen.set(MDC.get("traceId")))
                    .blockFirst();
            assertEquals("reactor-X", seen.get(),
                    "MDC traceId must propagate onto the boundedElastic scheduler thread");
        } finally {
            MDC.clear();
            Hooks.disableAutomaticContextPropagation();
        }
    }
}
