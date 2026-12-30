package com.agent.platform.providerguard;

import com.agent.platform.common.CryptoUtil;
import com.agent.platform.common.SafeUrlValidator;
import com.agent.platform.entity.AiModelProvider;
import com.agent.platform.mapper.ModelProviderMapper;
import com.agent.platform.service.ModelProviderService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 红队：测试连通性 / 拉取模型列表两个“临时 URL 不入先落库”的入口，发请求前必须过 SSRF 护栏。
 *
 * <p>契约对齐既有 {@code SafeUrlValidator}：仅 http/https；拒绝 userinfo、回环、RFC-1918 私网、
 * 链路本地、云元数据地址；公网 HTTPS 端点照常放行。本类不扩大私网放行范围。</p>
 */
@Timeout(value = 20)
class ProviderSsrfEntryGuardRedteamTest {

    private ModelProviderService newService() {
        return new ModelProviderService(mock(ModelProviderMapper.class), mock(CryptoUtil.class),
                new ObjectMapper());
    }

    @Test
    @DisplayName("fetch-models 拒绝非 HTTP 协议 / userinfo / 内网元数据地址")
    void fetchModelsRejectsUnsafeSchemesAndTargets() {
        ModelProviderService service = newService();
        List<String> unsafe = List.of(
                "file:///etc/passwd",
                "gopher://127.0.0.1/_config",
                "ftp://192.168.1.10/v1",
                "http://user:pass@example.com/v1",
                "http://169.254.169.254/latest/meta-data",
                "http://100.100.100.200/",
                "http://10.20.30.40/v1",
                "http://172.16.5.6/v1",
                "http://192.168.1.10/v1",
                "http://[::ffff:127.0.0.1]/v1",
                "http://2130706433/v1"
        );
        for (String url : unsafe) {
            assertThrows(IllegalArgumentException.class,
                    () -> service.fetchRemoteModels(url, null),
                    "必须在发请求前拒绝: " + url);
        }
    }

    @Test
    @DisplayName("护栏对公网 HTTPS 端点照常放行（不把护栏改成全拒，不发起真实出站）")
    void validatorAllowsPublicHttpsEndpoint() {
        assertDoesNotThrow(() -> SafeUrlValidator.validateModelBaseUrl(
                "https://api.deepseek.com/compatible-mode/v1", "DEEPSEEK"));
    }

    @Test
    @DisplayName("连通性测试对归属本人的私网地址仍在出站前拦截")
    void connectivityRejectsPrivateBaseUrlBeforeOutbound() {
        ModelProviderMapper mapper = mock(ModelProviderMapper.class);
        CryptoUtil crypto = mock(CryptoUtil.class);
        AiModelProvider p = new AiModelProvider();
        p.setId(9L);
        p.setUserId(7L);
        p.setIsSystem(0);
        p.setEnabled(1);
        p.setProviderType("CUSTOM");
        p.setBaseUrl("http://169.254.169.254/v1");
        p.setDefaultModel("m");
        p.setApiKeyEnc("enc::x");
        when(mapper.selectById(9L)).thenReturn(p);

        ModelProviderService service = new ModelProviderService(mapper, crypto, new ObjectMapper());
        assertThrows(IllegalArgumentException.class, () -> service.testConnectivity(7L, 9L));
    }
}
