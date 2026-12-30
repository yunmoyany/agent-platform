package com.agent.platform.service;

import com.agent.platform.common.BusinessException;
import com.agent.platform.mapper.McpServerMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * KB-09/B12: MCP SSE endpoint event must stay same-origin and keep scheme; malicious absolute
 * redirects to another host (or link-local / metadata) must be rejected.
 */
class McpClientServiceFixTest {

    private final McpClientService service = new McpClientService(mock(McpServerMapper.class), new ObjectMapper());

    @Test
    void relativeEndpointEventStaysOnSameHost() {
        String resolved = service.resolveRelativeUrl("http://203.0.113.10:8080/sse", "/messages?session=abc");
        assertEquals("http://203.0.113.10:8080/messages?session=abc", resolved);
    }

    @Test
    void absoluteRedirectToOtherHostIsRejected() {
        assertThrows(BusinessException.class, () ->
                service.resolveRelativeUrl("http://203.0.113.10:8080/sse", "http://203.0.113.11:9000/tools"));
    }

    @Test
    void redirectToLinkLocalMetadataIsRejected() {
        assertThrows(Exception.class, () ->
                service.resolveRelativeUrl("http://203.0.113.10:8080/sse", "http://169.254.169.254/latest/meta-data"));
    }

    @Test
    void httpsToHttpDowngradeIsRejected() {
        assertThrows(BusinessException.class, () ->
                service.resolveRelativeUrl("https://203.0.113.10:8443/sse", "http://203.0.113.10:8080/tools"));
    }
}
