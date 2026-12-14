package com.agent.platform.common;

import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class TraceIdFilterTest {

    @Test
    void preservesValidTraceIdAndAlwaysClearsMdcAfterRequest() throws Exception {
        TraceIdFilter filter = new TraceIdFilter();
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/health");
        req.addHeader(TraceIdFilter.TRACE_ID_HEADER, "trace_valid_123456");
        MockHttpServletResponse resp = new MockHttpServletResponse();

        AtomicReference<String> observedMdc = new AtomicReference<>();
        FilterChain chain = (r, s) -> observedMdc.set(MDC.get(TraceIdFilter.TRACE_ID_KEY));

        filter.doFilter(req, resp, chain);

        assertEquals("trace_valid_123456", observedMdc.get());
        assertEquals("trace_valid_123456", resp.getHeader(TraceIdFilter.TRACE_ID_HEADER));
        assertNull(MDC.get(TraceIdFilter.TRACE_ID_KEY), "MDC must always be cleared in finally");
    }

    @Test
    void rejectsCrlfLogForgingHeaderAndGeneratesCleanTraceId() throws Exception {
        TraceIdFilter filter = new TraceIdFilter();
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/health");
        req.addHeader(TraceIdFilter.TRACE_ID_HEADER, "bad-id\r\nFAKE_ADMIN_LOGIN");
        MockHttpServletResponse resp = new MockHttpServletResponse();

        filter.doFilter(req, resp, (r, s) -> {});

        String assigned = resp.getHeader(TraceIdFilter.TRACE_ID_HEADER);
        assertNotNull(assigned);
        assertEquals(16, assigned.length());
        assertFalse(assigned.contains("\r") || assigned.contains("\n") || assigned.contains("FAKE"));
        assertNull(MDC.get(TraceIdFilter.TRACE_ID_KEY));
    }
}
