package com.agent.platform.service;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.CryptoUtil;
import com.agent.platform.entity.AiModelProvider;
import com.agent.platform.mapper.ModelProviderMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * KB-05: connectivity test must not let a user probe another user's private provider/API key.
 */
class ModelProviderIdorFixTest {

    private final ModelProviderMapper providerMapper = mock(ModelProviderMapper.class);
    private final CryptoUtil cryptoUtil = mock(CryptoUtil.class);
    private final ModelProviderService service = new ModelProviderService(providerMapper, cryptoUtil, new ObjectMapper());

    @Test
    void privateProviderOfAnotherUserIsForbidden() {
        AiModelProvider p = new AiModelProvider();
        p.setId(3L);
        p.setUserId(99L);
        p.setIsSystem(0);
        p.setProviderType("OPENAI_COMPATIBLE");
        p.setBaseUrl("http://203.0.113.10/v1");
        p.setDefaultModel("m");
        p.setApiKeyEnc("secret");
        when(providerMapper.selectById(3L)).thenReturn(p);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.testConnectivity(7L, 3L));
        assertEquals("FORBIDDEN", ex.getErrorCode().name());
        verifyNoInteractions(cryptoUtil);
    }
}
