package com.agent.platform.providerguard;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.CryptoUtil;
import com.agent.platform.entity.AiModelProvider;
import com.agent.platform.mapper.ModelProviderMapper;
import com.agent.platform.service.ModelProviderService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 红队：连通性测试 / 模型列表拉取失败时，返回给前端的错误文本不得回显目标 URL、主机/端口、
 * 上游异常明细或 API Key。
 *
 * <p>仅使用本机回环桩（OLLAMA 豁免端口 11434），不向公网或内网 IP 发起真实请求。</p>
 */
@Timeout(value = 20)
class ProviderConnectivityErrorLeakRedteamTest {

    private static final int STUB_PORT = 11434;
    private static final String LEAK_MARKER = "leak-marker-9f31";
    private static final String RAW_KEY = "ollama-key-8f31a2";

    private ModelProviderMapper providerMapper;
    private CryptoUtil cryptoUtil;
    private HttpServer stub;

    @BeforeEach
    void setUp() throws Exception {
        providerMapper = mock(ModelProviderMapper.class);
        cryptoUtil = mock(CryptoUtil.class);
        // 500 桩：响应体中携带内部标记，观察异常消息是否把上游正文/明细带回前端。
        stub = HttpServer.create(new InetSocketAddress("127.0.0.1", STUB_PORT), 0);
        stub.createContext("/", exchange -> {
            byte[] body = ("internal failure token=" + LEAK_MARKER).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(500, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
            exchange.close();
        });
        stub.start();
        Assumptions.assumeTrue(stub != null, "本机 11434 端口被占用，跳过回环桩用例");
    }

    @AfterEach
    void tearDown() {
        if (stub != null) {
            stub.stop(0);
        }
    }

    private AiModelProvider ollamaProvider() {
        AiModelProvider p = new AiModelProvider();
        p.setId(1L);
        p.setUserId(7L);
        p.setIsSystem(0);
        p.setEnabled(1);
        p.setProviderType("OLLAMA");
        p.setBaseUrl("http://localhost:" + STUB_PORT);
        p.setCompletionsPath("/v1/chat/completions");
        p.setDefaultModel("m");
        p.setApiKeyEnc("enc::cipher");
        return p;
    }

    @Test
    @DisplayName("连通性测试失败消息不得回显目标 URL/主机端口/上游正文/API Key")
    void connectivityFailureMustNotEchoUrlHostBodyOrKey() {
        AiModelProvider p = ollamaProvider();
        when(providerMapper.selectById(1L)).thenReturn(p);
        when(cryptoUtil.decrypt("enc::cipher")).thenReturn(RAW_KEY);

        ModelProviderService service = new ModelProviderService(providerMapper, cryptoUtil, new ObjectMapper());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.testConnectivity(7L, 1L));

        String msg = ex.getMessage() == null ? "" : ex.getMessage();
        assertFalse(msg.contains("localhost"), "错误消息不得回显主机名: " + msg);
        assertFalse(msg.contains(String.valueOf(STUB_PORT)), "错误消息不得回显端口: " + msg);
        assertFalse(msg.contains("/v1/chat/completions"), "错误消息不得回显请求路径: " + msg);
        assertFalse(msg.contains(LEAK_MARKER), "错误消息不得回显上游响应正文: " + msg);
        assertFalse(msg.contains(RAW_KEY), "错误消息不得回显 API Key: " + msg);
    }

    @Test
    @DisplayName("拉取模型列表失败消息不得回显目标 URL/主机端口/上游正文/API Key")
    void fetchModelsFailureMustNotEchoUrlHostBodyOrKey() {
        ModelProviderService service = new ModelProviderService(providerMapper, cryptoUtil, new ObjectMapper());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.fetchRemoteModels("http://localhost:" + STUB_PORT, RAW_KEY));

        String msg = ex.getMessage() == null ? "" : ex.getMessage();
        assertFalse(msg.contains("localhost"), "错误消息不得回显主机名: " + msg);
        assertFalse(msg.contains(String.valueOf(STUB_PORT)), "错误消息不得回显端口: " + msg);
        assertFalse(msg.contains(LEAK_MARKER), "错误消息不得回显上游响应正文: " + msg);
        assertFalse(msg.contains(RAW_KEY), "错误消息不得回显 API Key: " + msg);
    }
}
