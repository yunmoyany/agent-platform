package com.agent.platform.service;

import com.agent.platform.common.BusinessException;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Qdrant 客户端边界回环测试：仅连接本进程 127.0.0.1 随机端口桩，不访问真实中间件。
 * 覆盖：集合并发创建 409 幂等容忍；检索异常上抛消息经脱敏，不含内网 IP / 端口 / API Key。
 */
class RagQdrantLoopbackTest {

    private HttpServer server;
    private int port;

    @BeforeEach
    void startStub() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        port = server.getAddress().getPort();
        server.createContext("/collections/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            byte[] body = "".getBytes(StandardCharsets.UTF_8);
            int status;
            if (exchange.getRequestMethod().equals("GET")) {
                status = 404; // 集合尚不存在
            } else if (exchange.getRequestMethod().equals("PUT") && !path.contains("/index")) {
                status = 409; // 并发启动时集合已被其它节点创建
            } else if (exchange.getRequestMethod().equals("POST")) {
                body = "backend connect to 10.20.30.40:6333 failed, apiKey=sk-secret-key-123".getBytes(StandardCharsets.UTF_8);
                status = 500;
            } else {
                status = 200;
            }
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
            if (body.length > 0) {
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(body);
                }
            }
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stopStub() {
        if (server != null) server.stop(0);
    }

    private QdrantClientService newService() throws Exception {
        QwenEmbeddingService embedding = mock(QwenEmbeddingService.class);
        when(embedding.getDimensions()).thenReturn(1024);
        QdrantClientService service = new QdrantClientService(embedding);
        Field urlField = QdrantClientService.class.getDeclaredField("qdrantUrl");
        urlField.setAccessible(true);
        urlField.set(service, "http://127.0.0.1:" + port);
        return service;
    }

    @Test
    void ensureCollectionToleratesAlreadyExists409AsIdempotent() throws Exception {
        QdrantClientService service = newService();
        // GET 404 后 PUT 创建返回 409，必须被安全忽略，不得上抛
        assertDoesNotThrow(service::ensureCollection);
    }

    @Test
    void searchFailureMessageIsSanitized() throws Exception {
        QdrantClientService service = newService();
        service.ensureCollection();

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.search(List.of(0.1, 0.2), 1L, List.of(1L), 5, 0.0));

        String msg = ex.getMessage();
        assertNotNull(msg);
        assertFalse(msg.contains("10.20.30.40"), "内网 IP 不得进入上抛异常消息: " + msg);
        assertFalse(msg.contains("6333"), "内网端口不得进入上抛异常消息: " + msg);
        assertFalse(msg.contains("sk-secret-key-123"), "API Key 明文不得进入上抛异常消息: " + msg);
        assertNotNull(ex.getCause(), "原始异常堆栈必须作为 cause 保留在服务端日志");
    }
}
