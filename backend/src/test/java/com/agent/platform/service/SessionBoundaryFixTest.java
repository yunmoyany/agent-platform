package com.agent.platform.service;

import com.agent.platform.common.BusinessException;
import com.agent.platform.entity.AiAgent;
import com.agent.platform.entity.AiMessage;
import com.agent.platform.entity.AiSession;
import com.agent.platform.mapper.AgentMapper;
import com.agent.platform.mapper.MessageMapper;
import com.agent.platform.mapper.SessionMapper;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Boundary coverage: history REST endpoint keeps an ascending newest-N window, and session titles
 * are truncated by code point so surrogate pairs (emoji) are never split into illegal halves.
 */
class SessionBoundaryFixTest {

    @BeforeAll
    static void initMybatisPlusCache() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiMessage.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiSession.class);
    }

    private HistoryService newService(SessionMapper sm, MessageMapper mm, AgentMapper am) {
        return new HistoryService(sm, mm, am, null, new ObjectMapper());
    }

    @Test
    void listMessagesReturnsNewestWindowInAscendingOrder() {
        SessionMapper sm = mock(SessionMapper.class);
        MessageMapper mm = mock(MessageMapper.class);
        AiSession owned = new AiSession();
        owned.setId(42L);
        owned.setUserId(1L);
        when(sm.selectById(42L)).thenReturn(owned);

        // Mock returns newest first (DESC), as the mapper query does.
        List<AiMessage> rows = new ArrayList<>();
        for (long id = 5; id >= 1; id--) {
            AiMessage m = new AiMessage();
            m.setId(id);
            m.setSessionId(42L);
            m.setRole(id % 2 == 0 ? "assistant" : "user");
            m.setContent("msg-" + id);
            rows.add(m);
        }
        when(mm.selectList(any())).thenReturn(rows);

        HistoryService service = newService(sm, mm, mock(AgentMapper.class));
        List<AiMessage> result = service.listMessages(1L, 42L);

        assertEquals(List.of(1L, 2L, 3L, 4L, 5L), result.stream().map(AiMessage::getId).toList());
        verify(mm, times(1)).selectList(any());
    }

    @Test
    void listMessagesRejectsForeignSession() {
        SessionMapper sm = mock(SessionMapper.class);
        when(sm.selectById(42L)).thenReturn(null);

        HistoryService service = newService(sm, mock(MessageMapper.class), mock(AgentMapper.class));
        assertThrows(BusinessException.class, () -> service.listMessages(1L, 42L));
    }

    @Test
    void renameTitleIsTruncatedByCodePointWithoutSplittingEmoji() {
        SessionMapper sm = mock(SessionMapper.class);
        AiSession owned = new AiSession();
        owned.setId(42L);
        owned.setUserId(1L);
        when(sm.selectById(42L)).thenReturn(owned);

        HistoryService service = newService(sm, mock(MessageMapper.class), mock(AgentMapper.class));
        String longTitle = "a".repeat(100) + "🙂🙂🙂";
        AiSession updated = service.renameSession(1L, 42L, longTitle);

        String title = updated.getTitle();
        assertTrue(title.codePointCount(0, title.length()) <= 100,
                "code points=" + title.codePointCount(0, title.length()));
        char last = title.charAt(title.length() - 1);
        assertFalse(Character.isLowSurrogate(last), "rename title must not end on a half surrogate");
    }

    @Test
    void autoDerivedTitleStaysUnderCodePointLimit() {
        SessionMapper sm = mock(SessionMapper.class);
        MessageMapper mm = mock(MessageMapper.class);
        AiSession owned = new AiSession();
        owned.setId(42L);
        owned.setUserId(1L);
        owned.setMessageCount(0);
        when(sm.selectById(42L)).thenReturn(owned);

        HistoryService service = newService(sm, mm, mock(AgentMapper.class));
        // Long question containing an emoji surrogate pair.
        String userMessage = "这是一段很长的用户提问，用来验证自动生成的会话标题会按字符截断🙂" + "细节".repeat(30);
        service.appendUserMessage(1L, 42L, userMessage, 10L, "auto");

        String title = owned.getTitle();
        assertNotNull(title);
        assertTrue(title.codePointCount(0, title.length()) <= 24,
                "auto title code points=" + title.codePointCount(0, title.length()));
        char last = title.charAt(title.length() - 1);
        assertFalse(Character.isLowSurrogate(last), "auto title must not end on a half surrogate");
    }
}
