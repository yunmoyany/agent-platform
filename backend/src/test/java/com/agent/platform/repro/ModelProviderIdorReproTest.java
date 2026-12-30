package com.agent.platform.repro;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.CryptoUtil;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.entity.AiModelProvider;
import com.agent.platform.mapper.ModelProviderMapper;
import com.agent.platform.service.ModelProviderService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * 对抗性回归测试：模型供应商连通性测试接口的归属校验契约（IDOR）。
 *
 * <p>对应审计报告：rag-kb.md KB-05（testConnectivity 以 write=false 走 requireAccessible，
 * 跳过 user_id 归属比对，用户 A 可对用户 B 的私有供应商触发出站请求并读取响应片段）。</p>
 *
 * <p>黑盒观测点：mock mapper 返回一条属于他人的私有供应商记录，调用 testConnectivity。
 * 正确行为：归属不符必须在解密 API Key、发出任何出站请求之前以 FORBIDDEN/NOT_FOUND 拒绝。
 * 测试中 baseUrl 使用私网 IP，确保基线即使越过归属校验，也会在 SSRF 护栏处停下——
 * 不会发起真实网络请求；断言聚焦“归属层必须先拦截”。</p>
 */
@Timeout(value = 20)
class ModelProviderIdorReproTest {

    /**
     * KB-05：user 1 访问 user 2 的私有供应商（isSystem=0）执行连通性测试，必须 403 拒绝，
     * 且不得进入解密 Key / 出站探测环节。
     */
    @Test
    @DisplayName("KB-05: 越权测试他人私有供应商连通性必须被拒绝")
    void foreignPrivateProviderTestConnectivityMustBeForbidden() {
        ModelProviderMapper providerMapper = mock(ModelProviderMapper.class);
        CryptoUtil cryptoUtil = mock(CryptoUtil.class);

        AiModelProvider foreign = new AiModelProvider();
        foreign.setId(5L);
        foreign.setUserId(2L); // 供应商属于用户 2
        foreign.setIsSystem(0);
        foreign.setEnabled(1);
        foreign.setProviderType("CUSTOM");
        foreign.setBaseUrl("http://10.9.9.9:8080/v1"); // 私网地址，基线越过归属校验后也会被 SSRF 拦下
        foreign.setApiKeyEnc("enc::ciphertext");
        foreign.setDefaultModel("secret-model");
        when(providerMapper.selectById(5L)).thenReturn(foreign);
        when(cryptoUtil.decrypt(any())).thenReturn("sk-should-not-be-used");

        ModelProviderService service = new ModelProviderService(providerMapper, cryptoUtil, new ObjectMapper());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.testConnectivity(1L, 5L));

        assertEquals(ErrorCode.FORBIDDEN, ex.getErrorCode(),
                "私有供应商越权访问必须抛 FORBIDDEN，实际: " + ex.getErrorCode());
        verify(cryptoUtil, never()).decrypt(any());
    }
}
