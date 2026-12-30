package com.agent.platform.providerguard;

import com.agent.platform.common.CryptoUtil;
import com.agent.platform.entity.AiModelProvider;
import com.agent.platform.mapper.ModelProviderMapper;
import com.agent.platform.service.ModelProviderService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 红队：Provider 凭证回显与更新保留契约。
 *
 * <ul>
 *   <li>响应 VO 只能给掩码 + hasApiKey 布尔，不回传明文/密文；</li>
 *   <li>更新时前端把掩码值回传（形如 {@code sk-ab****wxyz} / {@code ****}）必须按“未修改”处理，
 *       不得把掩码当新密钥加密落库（否则下次调模型全挂）；</li>
 *   <li>传入明文新密钥时正常轮换；不传 Key 时保留原密文。</li>
 * </ul>
 */
class ProviderCredentialMaskRetentionRedteamTest {

    private ModelProviderService newService(ModelProviderMapper mapper, CryptoUtil crypto) {
        return new ModelProviderService(mapper, crypto, new ObjectMapper());
    }

    private ModelProviderService.SaveProviderReq req(String name, String baseUrl, String apiKey) {
        ModelProviderService.SaveProviderReq r = new ModelProviderService.SaveProviderReq();
        r.setName(name);
        r.setBaseUrl(baseUrl);
        r.setDefaultModel("m");
        r.setApiKey(apiKey);
        return r;
    }

    @Test
    @DisplayName("更新回传掩码值时保留原密文，绝不把掩码当新密钥加密落库")
    void updateMaskedKeyPreservesStoredCiphertext() {
        ModelProviderMapper mapper = mock(ModelProviderMapper.class);
        CryptoUtil crypto = mock(CryptoUtil.class);
        AiModelProvider existing = new AiModelProvider();
        existing.setId(1L);
        existing.setUserId(7L);
        existing.setIsSystem(0);
        existing.setEnabled(1);
        existing.setBaseUrl("https://api.deepseek.com/v1");
        existing.setApiKeyEnc("enc::stored-old");
        when(mapper.selectById(1L)).thenReturn(existing);

        ModelProviderService service = newService(mapper, crypto);
        service.update(7L, 1L, req("改名", "https://api.deepseek.com/v1", "sk-ab****wxyz"));

        verify(crypto, never()).encrypt(anyString());
        ArgumentCaptor<AiModelProvider> captor = ArgumentCaptor.forClass(AiModelProvider.class);
        verify(mapper).updateById(captor.capture());
        assertEquals("enc::stored-old", captor.getValue().getApiKeyEnc(),
                "掩码回传时必须保留原密文");
    }

    @Test
    @DisplayName("更新回传纯星号掩码时同样保留原密文")
    void updateStarMaskPreservesStoredCiphertext() {
        ModelProviderMapper mapper = mock(ModelProviderMapper.class);
        CryptoUtil crypto = mock(CryptoUtil.class);
        AiModelProvider existing = new AiModelProvider();
        existing.setId(2L);
        existing.setUserId(7L);
        existing.setIsSystem(0);
        existing.setEnabled(1);
        existing.setBaseUrl("https://api.deepseek.com/v1");
        existing.setApiKeyEnc("enc::stored-old-2");
        when(mapper.selectById(2L)).thenReturn(existing);

        ModelProviderService service = newService(mapper, crypto);
        service.update(7L, 2L, req("改名", "https://api.deepseek.com/v1", "****"));

        verify(crypto, never()).encrypt(anyString());
        ArgumentCaptor<AiModelProvider> captor = ArgumentCaptor.forClass(AiModelProvider.class);
        verify(mapper).updateById(captor.capture());
        assertEquals("enc::stored-old-2", captor.getValue().getApiKeyEnc());
    }

    @Test
    @DisplayName("传入明文新密钥时正常轮换加密")
    void updatePlaintextKeyRotatesCiphertext() {
        ModelProviderMapper mapper = mock(ModelProviderMapper.class);
        CryptoUtil crypto = mock(CryptoUtil.class);
        AiModelProvider existing = new AiModelProvider();
        existing.setId(3L);
        existing.setUserId(7L);
        existing.setIsSystem(0);
        existing.setEnabled(1);
        existing.setBaseUrl("https://api.deepseek.com/v1");
        existing.setApiKeyEnc("enc::old");
        when(mapper.selectById(3L)).thenReturn(existing);
        when(crypto.encrypt("sk-new-real-12345")).thenReturn("enc::new");

        ModelProviderService service = newService(mapper, crypto);
        service.update(7L, 3L, req("改名", "https://api.deepseek.com/v1", "sk-new-real-12345"));

        verify(crypto).encrypt("sk-new-real-12345");
        ArgumentCaptor<AiModelProvider> captor = ArgumentCaptor.forClass(AiModelProvider.class);
        verify(mapper).updateById(captor.capture());
        assertEquals("enc::new", captor.getValue().getApiKeyEnc());
    }

    @Test
    @DisplayName("更新不传 Key 时保留原密文")
    void updateBlankKeyPreservesStoredCiphertext() {
        ModelProviderMapper mapper = mock(ModelProviderMapper.class);
        CryptoUtil crypto = mock(CryptoUtil.class);
        AiModelProvider existing = new AiModelProvider();
        existing.setId(4L);
        existing.setUserId(7L);
        existing.setIsSystem(0);
        existing.setEnabled(1);
        existing.setBaseUrl("https://api.deepseek.com/v1");
        existing.setApiKeyEnc("enc::kept");
        when(mapper.selectById(4L)).thenReturn(existing);

        ModelProviderService service = newService(mapper, crypto);
        service.update(7L, 4L, req("改名", "https://api.deepseek.com/v1", null));

        verify(crypto, never()).encrypt(anyString());
        ArgumentCaptor<AiModelProvider> captor = ArgumentCaptor.forClass(AiModelProvider.class);
        verify(mapper).updateById(captor.capture());
        assertEquals("enc::kept", captor.getValue().getApiKeyEnc());
    }

    @Test
    @DisplayName("新建时掩码值按空 Key 处理，不落库掩码")
    void createMaskedKeyTreatedAsBlank() {
        ModelProviderMapper mapper = mock(ModelProviderMapper.class);
        CryptoUtil crypto = mock(CryptoUtil.class);

        ModelProviderService service = newService(mapper, crypto);
        ModelProviderService.ProviderVO vo = service.create(7L,
                req("自定义", "https://api.deepseek.com/v1", "sk-ab****wxyz"));

        verify(crypto, never()).encrypt(anyString());
        ArgumentCaptor<AiModelProvider> captor = ArgumentCaptor.forClass(AiModelProvider.class);
        verify(mapper).insert(captor.capture());
        assertEquals("", captor.getValue().getApiKeyEnc());
        assertFalse(vo.isHasApiKey());
    }

    @Test
    @DisplayName("响应 VO 不暴露明文/密文字段，仅掩码 + hasApiKey")
    void voExposesNoPlaintextOrCiphertextKeyField() {
        Set<String> fields = Arrays.stream(ModelProviderService.ProviderVO.class.getDeclaredFields())
                .map(f -> f.getName().toLowerCase())
                .collect(Collectors.toSet());
        List<String> leaked = fields.stream()
                .filter(n -> n.contains("apikeyenc") || n.equals("apikey") || n.contains("secret"))
                .toList();
        assertTrue(leaked.isEmpty(), "VO 暴露了凭证字段: " + leaked);
        assertTrue(fields.contains("apikeymasked"));
        assertTrue(fields.contains("hasapikey"));
    }
}
