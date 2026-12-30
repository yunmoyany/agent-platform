package com.agent.platform.service.sandbox;

import com.agent.platform.controller.SandboxController;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.*;

class SandboxSpringWiringTest {

    @Test
    void springBindsRelaxedConfigurationPropertiesAndWiresBeansWithoutDocker() {
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            ctx.getEnvironment().getPropertySources().addFirst(
                    new org.springframework.core.env.MapPropertySource("sandboxTestProps", java.util.Map.of(
                            "app.sandbox.enabled", "false",
                            "app.sandbox.max-code-chars", "4096",
                            "app.sandbox.max-timeout-seconds", "12",
                            "app.sandbox.max-concurrent-containers", "2",
                            "app.sandbox.rate-limit-per-minute", "5"
                    )));
            ctx.getDefaultListableBeanFactory().registerSingleton("meterRegistry", new SimpleMeterRegistry());
            ctx.register(org.springframework.boot.autoconfigure.context.ConfigurationPropertiesAutoConfiguration.class,
                    SandboxProperties.class, SandboxExecutionService.class, SandboxController.class);
            ctx.refresh();

            SandboxProperties props = ctx.getBean(SandboxProperties.class);
            assertFalse(props.isEnabled());
            assertEquals(4_096, props.getMaxCodeChars());
            assertEquals(12, props.getMaxTimeoutSeconds());
            assertEquals(2, props.getMaxConcurrentContainers());
            assertEquals(5, props.getRateLimitPerMinute());
            assertEquals("python:3.12-alpine", props.getImage());

            SandboxController controller = ctx.getBean(SandboxController.class);
            assertNotNull(controller);
            assertNotNull(ctx.getBean(SandboxExecutionService.class));
        }
    }

    @Test
    void defaultsAreSafeDisabledAndBounded() {
        SandboxProperties props = new SandboxProperties();
        props.setMaxConcurrentContainers(10_000);
        props.setTimeoutSeconds(-5);

        assertFalse(props.isEnabled(), "Sandbox must be disabled by default");
        assertEquals(32, props.getMaxConcurrentContainers(), "Setter must clamp extreme concurrency values");
        assertEquals(1, props.getTimeoutSeconds());
        assertEquals("docker", props.getDockerExecutable());
    }
}
