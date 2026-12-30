package com.agent.platform.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.agent.platform.entity.AiMcpServer;
import com.agent.platform.mapper.McpServerMapper;
import com.agent.platform.service.McpClientService.SseSession;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Lifecycle tests for the per-session MCP SSE reader executor: closing a session must shut the
 * executor down and the reader thread must exit within a bounded wait. No real network I/O.
 */
class McpSessionExecutorLifecycleTest {

    @Test
    void sessionExecutorShutsDownAndTerminatesOnClose() throws Exception {
        SseSession session = new SseSession(42L, "http://127.0.0.1:42/sse", Map.of());
        assertFalse(session.executor.isShutdown());

        session.close();

        assertTrue(session.executor.isShutdown(), "session executor must stop accepting tasks on close");
        assertTrue(session.executor.awaitTermination(2, TimeUnit.SECONDS),
                "reader thread must exit after the session closes");
        assertTrue(session.executor.isTerminated());
    }

    @Test
    void shutdownAllClosesEverySessionExecutor() throws Exception {
        TestableMcpService svc = new TestableMcpService(8, 300);
        AiMcpServer s1 = server(1L);
        AiMcpServer s2 = server(2L);
        SseSession a = svc.getOrCreateSseSession(s1, Map.of());
        SseSession b = svc.getOrCreateSseSession(s2, Map.of());

        svc.shutdownAll();

        assertTrue(a.executor.isShutdown());
        assertTrue(b.executor.isShutdown());
    }

    private static AiMcpServer server(long id) {
        AiMcpServer s = new AiMcpServer();
        s.setId(id);
        s.setUserId(7L);
        s.setEndpointUrl("http://127.0.0.1:" + id + "/sse");
        s.setTransportType("SSE");
        s.setEnabled(1);
        return s;
    }

    /** Service whose SSE opener never touches the network. */
    static final class TestableMcpService extends McpClientService {
        TestableMcpService(int maxSessions, double idleTimeoutSeconds) {
            super(Mockito.mock(McpServerMapper.class), new ObjectMapper(), maxSessions, (long) idleTimeoutSeconds);
        }

        @Override
        protected SseSession openSseSession(AiMcpServer server, Map<String, String> headers) {
            return new SseSession(server.getId(), server.getEndpointUrl(), headers);
        }
    }
}
