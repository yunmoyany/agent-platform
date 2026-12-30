package com.agent.platform.hitlmask;

import com.agent.platform.entity.AiApprovalRequest;
import com.agent.platform.mapper.ApprovalRequestMapper;
import com.agent.platform.service.AgentCheckpointService;
import com.agent.platform.service.HitlApprovalService;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * {@link HitlApprovalService#createPending} persists a masked approval row; the checkpoint hook still
 * receives the original params so resume replay is not broken.
 */
class HitlApprovalPersistenceMaskTest {

    @BeforeAll
    static void init() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""),
                AiApprovalRequest.class);
    }

    private ApprovalRequestMapper approvalMapper;
    private AgentCheckpointService checkpointService;
    private HitlApprovalService service;

    @BeforeEach
    void setUp() {
        approvalMapper = mock(ApprovalRequestMapper.class);
        checkpointService = mock(AgentCheckpointService.class);
        service = new HitlApprovalService(approvalMapper, null, new ObjectMapper(), checkpointService);
        when(approvalMapper.insert(any(AiApprovalRequest.class))).thenReturn(1);
    }

    @Test
    void approvalRowPersistsMaskedParamsBoundedTo2003() {
        StringBuilder pad = new StringBuilder("{\"cityName\":\"");
        for (int i = 0; i < 1900; i++) {
            pad.append("w");
        }
        pad.append("\",\"password\":\"plain-pw-987654\",\"token\":\"tok-secret-111\"}");
        String input = pad.toString();

        String approvalId = service.createPending(7L, 100L, "trace-persist",
                "executeReadOnlySql", "BUILTIN", input);

        ArgumentCaptor<AiApprovalRequest> captor = ArgumentCaptor.forClass(AiApprovalRequest.class);
        verify(approvalMapper).insert(captor.capture());
        String stored = captor.getValue().getToolParams();

        assertNotNull(stored);
        assertTrue(stored.length() <= 2003, "bounded by 2000 + ellipsis: " + stored.length());
        assertFalse(stored.contains("plain-pw-987654"), "plaintext password: " + stored);
        assertFalse(stored.contains("tok-secret-111"), "plaintext token: " + stored);
        assertTrue(stored.contains("******"), "mask placeholder missing: " + stored);

        // Checkpoint hook keeps the ORIGINAL params for resume replay.
        verify(checkpointService).createWaitingApproval(
                eq(7L), eq(100L), eq(approvalId), eq("executeReadOnlySql"), eq(input), isNull());
    }

    @Test
    void plainTextKvParamsAreMaskedInPersistedRow() {
        String input = "password=secret123;cityName=武汉;token=tok-4567";

        service.createPending(7L, 100L, "trace-kv", "queryCityInfo", "BUILTIN", input);

        ArgumentCaptor<AiApprovalRequest> captor = ArgumentCaptor.forClass(AiApprovalRequest.class);
        verify(approvalMapper).insert(captor.capture());
        String stored = captor.getValue().getToolParams();

        assertFalse(stored.contains("secret123"), stored);
        assertFalse(stored.contains("tok-4567"), stored);
        assertTrue(stored.contains("武汉"), stored);
    }

    @Test
    void nullParamsPersistAsEmptyWithoutNpe() {
        String approvalId = service.createPending(7L, 100L, "trace-null",
                "calculate", "BUILTIN", null);
        assertNotNull(approvalId);
        ArgumentCaptor<AiApprovalRequest> captor = ArgumentCaptor.forClass(AiApprovalRequest.class);
        verify(approvalMapper).insert(captor.capture());
        assertEquals("", captor.getValue().getToolParams());
    }
}
