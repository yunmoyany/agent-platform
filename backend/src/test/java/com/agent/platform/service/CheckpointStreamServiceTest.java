package com.agent.platform.service;

import com.agent.platform.entity.AiCheckpointEvent;
import com.agent.platform.entity.AiCheckpointStream;
import com.agent.platform.mapper.CheckpointEventMapper;
import com.agent.platform.mapper.CheckpointStreamMapper;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CheckpointStreamServiceTest {

    private CheckpointStreamMapper streamMapper;
    private CheckpointEventMapper eventMapper;
    private CheckpointStreamService service;

    @BeforeAll
    static void initLambdaCache() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, AiCheckpointStream.class);
        TableInfoHelper.initTableInfo(assistant, AiCheckpointEvent.class);
    }

    @BeforeEach
    void setUp() {
        streamMapper = mock(CheckpointStreamMapper.class);
        eventMapper = mock(CheckpointEventMapper.class);
        service = newService(20000, true);
    }

    private CheckpointStreamService newService(int maxEvents, boolean enabled) {
        return new CheckpointStreamService(streamMapper, eventMapper, new ObjectMapper(),
                "test-app", 24, 200, enabled, maxEvents, 60);
    }

    private AiCheckpointStream row(String key, Long userId, String state, int lastSeq, String leaseOwner) {
        AiCheckpointStream r = new AiCheckpointStream();
        r.setId(1L);
        r.setCheckpointKey(key);
        r.setUserId(userId);
        r.setSessionId(10L);
        r.setState(state);
        r.setLastSeq(lastSeq);
        r.setLeaseOwner(leaseOwner);
        r.setLeaseUntil(LocalDateTime.now().plusSeconds(60));
        r.setExpireAt(LocalDateTime.now().plusHours(24));
        return r;
    }

    @Test
    void openStreamGeneratesPrefixedKeyAndLeasesRowToThisNode() {
        String key = service.openStream(7L, 10L, 3L, "trace-1", 99L);
        assertTrue(key.startsWith("chk_"), "checkpoint key must use chk_ prefix: " + key);
        assertEquals(28, key.length(), "chk_ + 24 hex chars expected");

        ArgumentCaptor<AiCheckpointStream> captor = ArgumentCaptor.forClass(AiCheckpointStream.class);
        verify(streamMapper).insert(captor.capture());
        AiCheckpointStream inserted = captor.getValue();
        assertEquals(7L, inserted.getUserId());
        assertEquals(10L, inserted.getSessionId());
        assertEquals(3L, inserted.getAgentId());
        assertEquals("trace-1", inserted.getTraceId());
        assertEquals(99L, inserted.getUserMessageId());
        assertEquals(CheckpointStreamService.STATE_STREAMING, inserted.getState());
        assertEquals(0, inserted.getLastSeq());
        assertEquals(service.getNodeId(), inserted.getLeaseOwner());
        assertNotNull(inserted.getLeaseUntil());
        assertNotNull(inserted.getExpireAt());
    }

    @Test
    void appendEventAllocatesNextSeqAndPersistsSerializedPayload() {
        AiCheckpointStream r = row("chk_a", 7L, CheckpointStreamService.STATE_STREAMING, 4, service.getNodeId());
        when(streamMapper.selectForUpdate("chk_a")).thenReturn(r);
        when(streamMapper.update(isNull(), any())).thenReturn(1);

        int seq = service.appendEvent("chk_a", "token", java.util.Map.of("content", "hi"));

        assertEquals(5, seq, "next seq must be lastSeq + 1");
        ArgumentCaptor<AiCheckpointEvent> evCaptor = ArgumentCaptor.forClass(AiCheckpointEvent.class);
        verify(eventMapper).insert(evCaptor.capture());
        AiCheckpointEvent ev = evCaptor.getValue();
        assertEquals("chk_a", ev.getCheckpointKey());
        assertEquals(7L, ev.getUserId());
        assertEquals(10L, ev.getSessionId());
        assertEquals(5, ev.getSeq());
        assertEquals("token", ev.getEvent());
        assertTrue(ev.getPayloadJson().contains("\"content\":\"hi\""));
    }

    @Test
    void appendEventRejectsMissingRowForeignLeaseTerminalStateAndBlankKey() {
        when(streamMapper.selectForUpdate("gone")).thenReturn(null);
        assertEquals(-1, service.appendEvent("gone", "token", "x"));
        assertEquals(-1, service.appendEvent(" ", "token", "x"));
        assertEquals(-1, service.appendEvent(null, "token", "x"));

        when(streamMapper.selectForUpdate("foreign"))
                .thenReturn(row("foreign", 7L, CheckpointStreamService.STATE_STREAMING, 1, "another-node"));
        assertEquals(-1, service.appendEvent("foreign", "token", "x"));

        when(streamMapper.selectForUpdate("terminal"))
                .thenReturn(row("terminal", 7L, CheckpointStreamService.STATE_RESUMED, 1, service.getNodeId()));
        assertEquals(-1, service.appendEvent("terminal", "token", "x"));

        verify(eventMapper, never()).insert(any(AiCheckpointEvent.class));
    }

    @Test
    void appendEventTruncatesOversizedPayload() {
        AiCheckpointStream r = row("chk_big", 7L, CheckpointStreamService.STATE_STREAMING, 0, service.getNodeId());
        when(streamMapper.selectForUpdate("chk_big")).thenReturn(r);
        when(streamMapper.update(isNull(), any())).thenReturn(1);

        String huge = "x".repeat(9000);
        int seq = service.appendEvent("chk_big", "tool_start", java.util.Map.of("params", huge));
        assertEquals(1, seq);

        ArgumentCaptor<AiCheckpointEvent> captor = ArgumentCaptor.forClass(AiCheckpointEvent.class);
        verify(eventMapper).insert(captor.capture());
        assertEquals("{\"truncated\":true}", captor.getValue().getPayloadJson(),
                "payload larger than 8 KB must be replaced by a truncation marker");
    }

    @Test
    void appendEventOverLimitMarksStreamResumeFailed() {
        CheckpointStreamService tiny = newService(10, true);
        AiCheckpointStream r = row("chk_full", 7L, CheckpointStreamService.STATE_STREAMING, 10, tiny.getNodeId());
        when(streamMapper.selectForUpdate("chk_full")).thenReturn(r);
        when(streamMapper.update(isNull(), any())).thenReturn(1);

        int seq = tiny.appendEvent("chk_full", "token", "x");
        assertEquals(-1, seq);
        verify(streamMapper, times(1)).update(isNull(), any());
        verify(eventMapper, never()).insert(any(AiCheckpointEvent.class));
    }

    @Test
    void findOwnedRejectsRowBelongingToAnotherUser() {
        when(streamMapper.selectOne(any())).thenReturn(row("chk_owned", 7L, CheckpointStreamService.STATE_STREAMING, 0, "n"));
        assertNotNull(service.findOwned("chk_owned", 7L));
        assertNull(service.findOwned("chk_owned", 8L), "defense in depth: foreign user must get null");
        assertNull(service.findOwned("chk_owned", null));
        assertNull(service.findOwned(null, 7L));
    }

    @Test
    void listEventsReturnsEmptyForForeignUserAndQueriesOwnedEvents() {
        when(streamMapper.selectOne(any())).thenReturn(row("chk_list", 7L, CheckpointStreamService.STATE_STREAMING, 2, "n"));
        AiCheckpointEvent ev = new AiCheckpointEvent();
        ev.setSeq(3);
        when(eventMapper.selectList(any())).thenReturn(List.of(ev));

        assertTrue(service.listEvents("chk_list", 8L, 0, 50).isEmpty());
        verify(eventMapper, never()).selectList(any());

        List<AiCheckpointEvent> events = service.listEvents("chk_list", 7L, -5, 9999);
        assertEquals(1, events.size());
        verify(eventMapper).selectList(any());
    }

    @Test
    void finishStreamNeverOverwritesTerminalRowsAndUpdateMessageIdIgnoresNull() {
        when(streamMapper.update(isNull(), any())).thenReturn(0);
        assertEquals(0, service.finishStream("chk_x", CheckpointStreamService.STATE_RESUMED, null));
        assertEquals(0, service.finishStream(" ", CheckpointStreamService.STATE_RESUMED, null));
        assertEquals(0, service.updateAssistantMessageId("chk_x", null));
        verify(streamMapper, times(1)).update(isNull(), any());
    }

    @Test
    void sweepStreamsIsNoOpWhenDisabled() {
        CheckpointStreamService disabled = newService(20000, false);
        disabled.sweepStreams();
        verify(streamMapper, never()).update(isNull(), any());
        verify(streamMapper, never()).selectList(any());
    }

    @Test
    void sweepStreamsExpiresLeasesAndDeletesExpiredRowsWithEvents() {
        AiCheckpointStream expired = row("chk_old", 7L, CheckpointStreamService.STATE_RESUMED, 1, null);
        when(streamMapper.update(isNull(), any())).thenReturn(1);
        when(streamMapper.selectList(any())).thenReturn(List.of(expired));
        when(eventMapper.delete(any())).thenReturn(2);
        when(streamMapper.delete(any())).thenReturn(1);

        service.sweepStreams();

        verify(streamMapper, times(1)).update(isNull(), any());
        verify(eventMapper, times(1)).delete(any());
        verify(streamMapper, times(1)).delete(any());
    }
}
