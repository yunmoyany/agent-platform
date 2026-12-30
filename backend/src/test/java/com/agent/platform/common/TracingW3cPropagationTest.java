package com.agent.platform.common;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.TextMapGetter;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.yaml.snakeyaml.Yaml;

import jakarta.servlet.FilterChain;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies W3C Trace Context reception (the Micrometer OTel bridge delegates to the OTel W3C
 * propagator), the legacy filter's MDC cleanup, and the default tracing configuration keeps OTLP
 * export switched off. No collector / Jaeger / DB / Redis is involved.
 */
class TracingW3cPropagationTest {

    private static final TextMapGetter<Map<String, String>> GETTER = new TextMapGetter<>() {
        @Override
        public Iterable<String> keys(Map<String, String> carrier) {
            return carrier.keySet();
        }

        @Override
        public String get(Map<String, String> carrier, String key) {
            return carrier.get(key);
        }
    };

    @Test
    void w3cTraceparentIsExtractedWithMatchingUpstreamTraceId() {
        String traceId = "b6ca09606c798d17e43acb11e9130cdd";
        String spanId = "bacc6f57a6ab44b9";
        Map<String, String> carrier = Map.of(
                "traceparent", "00-" + traceId + "-" + spanId + "-01");

        Context ctx = W3CTraceContextPropagator.getInstance()
                .extract(Context.root(), carrier, GETTER);
        SpanContext sc = Span.fromContext(ctx).getSpanContext();

        assertTrue(sc.isValid(), "traceparent must parse into a valid remote span context");
        assertEquals(traceId, sc.getTraceId());
        assertEquals(spanId, sc.getSpanId());
    }

    @Test
    void malformedTraceparentYieldsInvalidSpanContext() {
        Map<String, String> carrier = Map.of("traceparent", "00-zzzz-not-a-valid-trace-id");

        Context ctx = W3CTraceContextPropagator.getInstance()
                .extract(Context.root(), carrier, GETTER);
        SpanContext sc = Span.fromContext(ctx).getSpanContext();

        assertFalse(sc.isValid(), "malformed traceparent must not produce a valid span context");
    }

    @Test
    void filterClearsLegacyAndOtelMdcKeysWhenNoActiveSpan() throws Exception {
        TraceIdFilter filter = new TraceIdFilter();
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/health");
        MockHttpServletResponse resp = new MockHttpServletResponse();

        java.util.concurrent.atomic.AtomicReference<String> mdcTrace = new java.util.concurrent.atomic.AtomicReference<>();
        FilterChain chain = (r, s) -> mdcTrace.set(MDC.get(TraceIdFilter.TRACE_ID_KEY));

        filter.doFilter(req, resp, chain);

        assertNotNull(mdcTrace.get());
        assertEquals(16, mdcTrace.get().length());
        assertNull(MDC.get(TraceIdFilter.TRACE_ID_KEY));
        assertNull(MDC.get(TraceIdFilter.OTEL_TRACE_ID_KEY));
        assertNull(MDC.get(TraceIdFilter.OTEL_SPAN_ID_KEY));
        assertTrue(resp.getHeader(TraceIdFilter.TRACE_ID_HEADER).matches("^[a-f0-9]{16}$"));
    }

    @Test
    void defaultConfigurationKeepsOtlpExportDisabledAndBindsSamplingDefaults() throws Exception {
        Map<String, Object> yml = new Yaml().load(new ClassPathResource("application.yml").getInputStream());
        @SuppressWarnings("unchecked")
        Map<String, Object> management = (Map<String, Object>) yml.get("management");
        @SuppressWarnings("unchecked")
        Map<String, Object> tracing = (Map<String, Object>) management.get("tracing");
        @SuppressWarnings("unchecked")
        Map<String, Object> otlp = (Map<String, Object>) management.get("otlp");
        @SuppressWarnings("unchecked")
        Map<String, Object> otlpTracing = (Map<String, Object>) otlp.get("tracing");
        @SuppressWarnings("unchecked")
        Map<String, Object> export = (Map<String, Object>) otlpTracing.get("export");

        // OTLP export defaults to off: the exporter bean is conditional on this property, so a
        // bare local start must not attempt to reach a collector on 4318.
        assertEquals("${OTLP_TRACING_ENABLED:false}", export.get("enabled"));
        assertTrue(String.valueOf(otlpTracing.get("endpoint")).contains("4318"));
        @SuppressWarnings("unchecked")
        Map<String, Object> sampling = (Map<String, Object>) tracing.get("sampling");
        assertEquals("${TRACING_SAMPLING_PROBABILITY:0.1}", sampling.get("probability"));
    }
}
