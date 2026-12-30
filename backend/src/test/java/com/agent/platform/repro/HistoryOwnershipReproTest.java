package com.agent.platform.repro;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.entity.AiMessage;
import com.agent.platform.entity.AiSession;
import com.agent.platform.mapper.MessageMapper;
import com.agent.platform.mapper.SessionMapper;
import com.agent.platform.service.HistoryService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * 对抗性回归测试：会话历史写路径的归属校验契约。
 *
 * <p>对应审计报告：backend-core.md P2-4（appendAssistantMessage 不校验会话归属，消息落库只信任
 * 入参 sessionId；上游虽已校验，但写 assistant 消息路径缺少纵深 IDOR 防护，未来新调用方复用即可越权写他人会话）。</p>
 *
 * <p>黑盒观测点：mock 掉 mapper，让 sessionMapper 返回一个属于另一用户的会话记录，
 * 调用 appendAssistantMessage。正确行为：归属不符时必须抛 FORBIDDEN/NOT_FOUND，且不得写入任何消息、
 * 不得更新他人会话计数。修复者选择 403 或 404 均可，只要拦截发生在写库之前。</p>
 */
@Timeout(value = 20)
class HistoryOwnershipReproTest {

    private HistoryService newService(SessionMapper sessionMapper, MessageMapper messageMapper) {
        return new HistoryService(sessionMapper, messageMapper, mock(com.agent.platform.mapper.AgentMapper.class),
                mock(StringRedisTemplate.class), new ObjectMapper());
    }

    /**
     * P2-4：调用者 userId=1，会话记录属于 userId=2。写 assistant 消息必须被归属校验拦截，
     * 消息不得插入他人会话。
     */
    @Test
    @DisplayName("P2-4: 向他人会话追加 assistant 消息必须被拒绝且不入库")
    void assistantMessageToForeignSessionMustBeRejected() {
        SessionMapper sessionMapper = mock(SessionMapper.class);
        MessageMapper messageMapper = mock(MessageMapper.class);

        AiSession foreign = new AiSession();
        foreign.setId(42L);
        foreign.setUserId(2L); // 会话属于用户 2
        foreign.setMessageCount(3);
        when(sessionMapper.selectById(42L)).thenReturn(foreign);

        HistoryService service = newService(sessionMapper, messageMapper);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.appendAssistantMessage(1L, 42L, "assistant 回复",
                        null, null, 0, 0, 0L));

        assertTrue(ErrorCode.FORBIDDEN == ex.getErrorCode() || ErrorCode.NOT_FOUND == ex.getErrorCode(),
                "归属不符必须抛 FORBIDDEN 或 NOT_FOUND，实际: " + ex.getErrorCode());
        verify(messageMapper, never()).insert(any(AiMessage.class));
        verify(sessionMapper, never()).updateById(any(AiSession.class));
    }

    /**
     * P2-4：会话不存在时，写 assistant 消息不应静默返回 null（容易被上游当成落库成功），
     * 必须以明确的 NOT_FOUND 业务异常拒绝。
     */
    @Test
    @DisplayName("P2-4: 会话不存在时写 assistant 消息必须抛 NOT_FOUND 而非静默返回")
    void assistantMessageToMissingSessionMustThrowNotFound() {
        SessionMapper sessionMapper = mock(SessionMapper.class);
        MessageMapper messageMapper = mock(MessageMapper.class);
        when(sessionMapper.selectById(999L)).thenReturn(null);

        HistoryService service = newService(sessionMapper, messageMapper);

        assertThrows(BusinessException.class,
                () -> service.appendAssistantMessage(1L, 999L, "orphan", null, null, 0, 0, 0L));
        verify(messageMapper, never()).insert(any(AiMessage.class));
    }
}
