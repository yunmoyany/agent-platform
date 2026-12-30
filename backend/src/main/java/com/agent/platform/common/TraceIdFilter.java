package com.agent.platform.common;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Injects a sanitized correlation traceId into SLF4J MDC and response header `X-Trace-Id`.
 * Rejects malformed or CRLF-bearing client trace headers to prevent Log Forging (CWE-117).
 *
 * <p>When an OpenTelemetry span is already active for the current thread (the Micrometer OTel
 * bridge writes the 32-hex OTel traceId/spanId into the {@code traceId}/{@code spanId} MDC keys
 * for the duration of its scope), this filter does <em>not</em> overwrite those bridge-managed
 * values; it additionally snapshots the active OTel identifiers under dedicated keys so the
 * correlation id on the response header stays compatible with the legacy 16-hex / echo contract
 * while logs and the {@code ai_tool_log.trace_id} audit column can still correlate to the OTel
 * trace. The bridge itself owns the {@code traceId} MDC key inside an active span scope.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class TraceIdFilter extends OncePerRequestFilter {

    public static final String TRACE_ID_KEY = "traceId";
    public static final String TRACE_ID_HEADER = "X-Trace-Id";
    public static final String OTEL_TRACE_ID_KEY = "otelTraceId";
    public static final String OTEL_SPAN_ID_KEY = "otelSpanId";
    private static final Pattern SAFE_TRACE_ID = Pattern.compile("^[A-Za-z0-9_-]{8,64}$");

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String incoming = request.getHeader(TRACE_ID_HEADER);
        String traceId = (incoming != null && SAFE_TRACE_ID.matcher(incoming).matches())
                ? incoming
                : UUID.randomUUID().toString().replace("-", "").substring(0, 16);

        // Snapshot any already-active OTel span under dedicated MDC keys (the bridge keeps owning
        // the `traceId`/`spanId` keys while its scope is attached).
        SpanContext active = Span.current().getSpanContext();
        boolean otelActive = active != null && active.isValid();
        if (otelActive) {
            MDC.put(OTEL_TRACE_ID_KEY, active.getTraceId());
            MDC.put(OTEL_SPAN_ID_KEY, active.getSpanId());
        }

        MDC.put(TRACE_ID_KEY, traceId);
        response.setHeader(TRACE_ID_HEADER, traceId);
        try {
            filterChain.doFilter(request, response);
        } finally {
            MDC.remove(TRACE_ID_KEY);
            if (otelActive) {
                MDC.remove(OTEL_TRACE_ID_KEY);
                MDC.remove(OTEL_SPAN_ID_KEY);
            }
        }
    }
}
