package com.agent.platform.providerguard;

import com.agent.platform.common.CryptoUtil;
import com.agent.platform.mapper.ModelProviderMapper;
import com.agent.platform.service.ModelProviderService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * 红队：模型列表拉取（GET）不得跟随 302 跳转到第二个地址——SSRF 校验只在初始 URL 上执行，
 * 跟随重定向会把已校验的公网端点重定向到回环/内网目标而绕过护栏。
 *
 * <p>架构：A 桩（11434，OLLAMA 豁免）对任何路径返回 302 跳到 B 桩（回环临时端口）；
 * B 桩计数命中次数。修复后客户端必须关闭重定向跟随，B 桩收到 0 次请求。</p>
 */
@Timeout(value = 20)
class ProviderRedirectBypassRedteamTest {

    private static final int STUB_PORT = 11434;

    private HttpServer stubA;
    private HttpServer stubB;
    private final AtomicInteger hitsOnB = new AtomicInteger();

    @BeforeEach
    void setUp() throws Exception {
        ModelProviderMapper providerMapper = mock(ModelProviderMapper.class);
        CryptoUtil cryptoUtil = mock(CryptoUtil.class);

        stubB = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        stubB.createContext("/", exchange -> {
            hitsOnB.incrementAndGet();
            byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(404, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
            exchange.close();
        });
        stubB.start();
        int portB = stubB.getAddress().getPort();

        stubA = HttpServer.create(new InetSocketAddress("127.0.0.1", STUB_PORT), 0);
        stubA.createContext("/", exchange -> {
            exchange.getResponseHeaders().set("Location",
                    "http://127.0.0.1:" + portB + "/models");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        stubA.start();
    }

    @AfterEach
    void tearDown() {
        if (stubA != null) {
            stubA.stop(0);
        }
        if (stubB != null) {
            stubB.stop(0);
        }
    }

    @Test
    @DisplayName("GET 拉取模型列表不得跟随 302 跳转到第二个目标")
    void fetchModelsMustNotFollowRedirectToSecondTarget() {
        ModelProviderMapper providerMapper = mock(ModelProviderMapper.class);
        CryptoUtil cryptoUtil = mock(CryptoUtil.class);
        ModelProviderService service =
                new ModelProviderService(providerMapper, cryptoUtil, new ObjectMapper());

        assertThrows(Exception.class,
                () -> service.fetchRemoteModels("http://localhost:" + STUB_PORT, null));

        assertEquals(0, hitsOnB.get(),
                "客户端跟随了 302 重定向，B 桩收到 " + hitsOnB.get() + " 次请求（SSRF 重定向绕过）");
    }
}
