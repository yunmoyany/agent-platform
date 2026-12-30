package com.agent.platform.mcpcrypto;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.CryptoUtil;
import com.agent.platform.entity.AiMcpServer;
import com.agent.platform.mapper.McpServerMapper;
import com.agent.platform.service.McpClientService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.ArgumentCaptor;

import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * MCP 自定义请求头落库加密（AES-256-GCM 信封）回归测试。
 *
 * <p>纯 Mockito/内存，不发起真实网络、不连真实 DB：
 * 新落库必须为 {@code enc::} 密文信封且不含明文 secret；历史明文行透明可读；
 * 更新掩码保留原值后重新加密；VO/运行时解析均得到解密后的真实头且不回显密文；
 * 自定义密钥经 setter 注入生效；损坏密文抛通用业务错误且不泄露密文/密钥；超长明文拒绝。</p>
 */
@Timeout(value = 20)
class McpHeadersAtRestTest {

    private static final String DEFAULT_SECRET = "AgentPlatformAes256SecretKey2026";

    private McpServerMapper mapper;
    private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        mapper = mock(McpServerMapper.class);
        objectMapper = new ObjectMapper();
    }

    private McpClientService newService() {
        return new McpClientService(mapper, objectMapper);
    }

    private McpClientService.SaveMcpReq req(Map<String, String> headers) {
        McpClientService.SaveMcpReq r = new McpClientService.SaveMcpReq();
        r.setName("local-mcp");
        r.setTransportType("SSE");
        r.setEndpointUrl("http://93.184.216.34:8080/sse");
        r.setHeaders(headers);
        r.setEnabled(true);
        return r;
    }

    private Map<String, String> sampleHeaders() {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Authorization", "Bearer real-secret");
        h.put("X-Api-Key", "key-9");
        h.put("Content-Type", "application/json");
        return h;
    }

    @Test
    @DisplayName("新建落库：headersJson 为 enc:: 密文信封，不含明文 secret，可用默认密钥解密回原文")
    void createPersistsEncryptedEnvelopeWithoutPlaintext() {
        when(mapper.insert(any(AiMcpServer.class))).thenReturn(1);

        McpClientService service = newService();
        service.create(7L, req(sampleHeaders()));

        ArgumentCaptor<AiMcpServer> captor = ArgumentCaptor.forClass(AiMcpServer.class);
        verify(mapper).insert(captor.capture());
        String stored = captor.getValue().getHeadersJson();

        assertNotNull(stored);
        assertTrue(stored.startsWith("enc::"), "落库必须是 enc:: 加密信封");
        assertFalse(stored.contains("Bearer real-secret"), "密文不得包含明文 Authorization");
        assertFalse(stored.contains("key-9"), "密文不得包含明文 api key");

        CryptoUtil sameKey = new CryptoUtil(DEFAULT_SECRET);
        String plain = sameKey.decrypt(stored);
        assertTrue(plain.contains("Bearer real-secret"));
        assertTrue(plain.contains("key-9"));
    }

    @Test
    @DisplayName("历史明文 JSON 行：读取/toVO/运行时解析透明兼容，不要求迁移")
    void legacyPlaintextRowIsReadable() {
        AiMcpServer entity = new AiMcpServer();
        entity.setId(3L);
        entity.setUserId(7L);
        entity.setHeadersJson("{\"Authorization\":\"Bearer legacy-secret\",\"Content-Type\":\"application/json\"}");
        when(mapper.selectList(any())).thenReturn(List.of(entity));

        McpClientService service = newService();
        McpClientService.McpServerVO vo = service.listForUser(7L).get(0);

        assertEquals("Bearer legacy-secret", vo.getHeaders().get("Authorization"));
        assertEquals("application/json", vo.getHeaders().get("Content-Type"));
        vo.getHeaders().values().forEach(v -> assertFalse(v.startsWith("enc::")));
    }

    @Test
    @DisplayName("更新传掩码 ******：库内真实 secret 保留，合并结果重新加密落库，非提交头不被清空")
    void updateMaskKeepsStoredSecretAndReencrypts() {
        CryptoUtil cipher = new CryptoUtil(DEFAULT_SECRET);
        AiMcpServer existing = new AiMcpServer();
        existing.setId(22L);
        existing.setUserId(7L);
        existing.setHeadersJson(cipher.encrypt(
                "{\"Authorization\":\"Bearer real-secret\",\"X-Api-Key\":\"key-9\",\"Content-Type\":\"application/json\"}"));
        when(mapper.selectById(22L)).thenReturn(existing);
        when(mapper.updateById(any(AiMcpServer.class))).thenReturn(1);

        Map<String, String> incoming = new LinkedHashMap<>();
        incoming.put("Authorization", "******");
        incoming.put("Content-Type", "application/json");

        McpClientService service = newService();
        service.update(7L, 22L, req(incoming));

        ArgumentCaptor<AiMcpServer> captor = ArgumentCaptor.forClass(AiMcpServer.class);
        verify(mapper).updateById(captor.capture());
        String stored = captor.getValue().getHeadersJson();

        assertTrue(stored.startsWith("enc::"));
        String plain = cipher.decrypt(stored);
        assertTrue(plain.contains("Bearer real-secret"), "掩码保留库内原始 secret");
        assertTrue(plain.contains("key-9"), "未提交的既有头必须保留");
        assertFalse(plain.contains("******"), "掩码字面量不得落库");
    }

    @Test
    @DisplayName("VO 出参只给解密后的头值，绝不回传 enc:: 密文")
    void voNeverExposesEnvelope() {
        when(mapper.insert(any(AiMcpServer.class))).thenReturn(1);

        McpClientService service = newService();
        McpClientService.McpServerVO vo = service.create(7L, req(sampleHeaders()));

        vo.getHeaders().values().forEach(v -> {
            assertFalse(v == null || v.startsWith("enc::"));
        });
        assertEquals("Bearer real-secret", vo.getHeaders().get("Authorization"));
    }

    @Test
    @DisplayName("运行时解析：解密后拿到真实 Authorization 供出站请求头使用")
    void runtimeParseYieldsDecryptedRealSecret() throws Exception {
        CryptoUtil cipher = new CryptoUtil(DEFAULT_SECRET);
        String envelope = cipher.encrypt(
                "{\"Authorization\":\"Bearer runtime-secret\",\"X-Token\":\"tok-42\"}");

        McpClientService service = newService();
        Method parseHeaders = McpClientService.class.getDeclaredMethod("parseHeaders", String.class);
        parseHeaders.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, String> parsed = (Map<String, String>) parseHeaders.invoke(service, envelope);

        assertEquals("Bearer runtime-secret", parsed.get("Authorization"));
        assertEquals("tok-42", parsed.get("X-Token"));
    }

    @Test
    @DisplayName("自定义非默认密钥经 setter 注入：加解密闭环生效，默认密钥无法解开")
    void customSecretInjectedViaSetterWorks() {
        when(mapper.insert(any(AiMcpServer.class))).thenReturn(1);

        McpClientService service = newService();
        service.setCryptoUtil(new CryptoUtil("custom-secret-xyz-123"));
        service.create(7L, req(sampleHeaders()));

        ArgumentCaptor<AiMcpServer> captor = ArgumentCaptor.forClass(AiMcpServer.class);
        verify(mapper).insert(captor.capture());
        String stored = captor.getValue().getHeadersJson();
        assertTrue(stored.startsWith("enc::"));

        CryptoUtil customKey = new CryptoUtil("custom-secret-xyz-123");
        assertTrue(customKey.decrypt(stored).contains("Bearer real-secret"));

        CryptoUtil defaultKey = new CryptoUtil(DEFAULT_SECRET);
        assertThrows(IllegalStateException.class, () -> defaultKey.decrypt(stored));
    }

    @Test
    @DisplayName("损坏密文：抛通用业务异常，文案不泄露密文/密钥，不静默回退明文")
    void corruptEnvelopeThrowsGenericErrorWithoutLeak() {
        AiMcpServer entity = new AiMcpServer();
        entity.setId(5L);
        entity.setUserId(7L);
        entity.setHeadersJson("enc::####not-a-valid-base64-payload-####");
        when(mapper.selectList(any())).thenReturn(List.of(entity));

        McpClientService service = newService();
        BusinessException ex = assertThrows(BusinessException.class, () -> service.listForUser(7L));

        assertNotNull(ex.getMessage());
        assertFalse(ex.getMessage().contains("enc::"));
        assertFalse(ex.getMessage().contains("not-a-valid-base64"));
    }

    @Test
    @DisplayName("明文请求头超过 32KB 上限：拒绝落库且不写库")
    void oversizedHeadersAreRejected() {
        Map<String, String> huge = new LinkedHashMap<>();
        huge.put("X-Big", "x".repeat(40_000));

        McpClientService service = newService();
        assertThrows(BusinessException.class, () -> service.create(7L, req(huge)));
        verify(mapper, never()).insert(any(AiMcpServer.class));
    }
}
