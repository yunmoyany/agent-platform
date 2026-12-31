package com.agent.platform.controller;

import com.agent.platform.common.GlobalExceptionHandler;
import com.agent.platform.entity.AiCheckpointEvent;
import com.agent.platform.entity.AiCheckpointStream;
import com.agent.platform.security.AuthUser;
import com.agent.platform.service.AgentCheckpointService;
import com.agent.platform.service.CheckpointStreamService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.LocalDateTime;
import java.util.List;

import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * Standalone MockMvc tests for {@code GET /api/checkpoints/{checkpointKey}/events}.
 * Verifies ownership gating, paging parameter clamping and the safe event view shape.
 */
class AgentCheckpointEventsControllerTest {

    private static final Long USER_ID = 1001L;
    private static final String KEY = "chk_0123456789abcdef01234567";

    private CheckpointStreamService streamService;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        AgentCheckpointService checkpointService = mock(AgentCheckpointService.class);
        streamService = mock(CheckpointStreamService.class);
        mvc = MockMvcBuilders
                .standaloneSetup(new AgentCheckpointController(checkpointService, streamService, new ObjectMapper()))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
        AuthUser principal = new AuthUser(USER_ID, "tester", "USER", "jti-events-1");
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, List.of()));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private AiCheckpointEvent event(int seq, String name, String payloadJson, LocalDateTime createdAt) {
        AiCheckpointEvent e = new AiCheckpointEvent();
        e.setId(900L + seq);
        e.setCheckpointKey(KEY);
        e.setUserId(USER_ID);
        e.setSessionId(77L);
        e.setSeq(seq);
        e.setEvent(name);
        e.setPayloadJson(payloadJson);
        e.setCreatedAt(createdAt);
        return e;
    }

    private void stubOwned() {
        when(streamService.findOwned(eq(KEY), eq(USER_ID))).thenReturn(new AiCheckpointStream());
    }

    @Test
    void otherUsersKeyReturns404AndNeverQueriesEvents() throws Exception {
        when(streamService.findOwned(eq("chk_someone_else"), eq(USER_ID))).thenReturn(null);

        mvc.perform(get("/api/checkpoints/chk_someone_else/events"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404));

        verify(streamService, never()).listEvents(any(), any(), anyInt(), anyInt());
    }

    @Test
    void returnsPagedEventsWithParsedDataAndOnlySafeFields() throws Exception {
        stubOwned();
        AiCheckpointEvent first = event(4, "token", "{\"content\":\"你好\",\"index\":1}",
                LocalDateTime.of(2026, 1, 2, 3, 4, 5));
        AiCheckpointEvent second = event(5, "done", "{\"messageId\":42}",
                LocalDateTime.of(2026, 1, 2, 3, 4, 6));
        when(streamService.listEvents(eq(KEY), eq(USER_ID), eq(3), eq(50))).thenReturn(List.of(first, second));

        mvc.perform(get("/api/checkpoints/{key}/events", KEY)
                        .param("afterSeq", "3")
                        .param("limit", "50"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].seq").value(4))
                .andExpect(jsonPath("$.data[0].event").value("token"))
                .andExpect(jsonPath("$.data[0].data").isMap())
                .andExpect(jsonPath("$.data[0].data.content").value("你好"))
                .andExpect(jsonPath("$.data[0].data.index").value(1))
                .andExpect(jsonPath("$.data[0].createdAt").value("2026-01-02T03:04:05"))
                .andExpect(jsonPath("$.data[1].seq").value(5))
                .andExpect(jsonPath("$.data[1].event").value("done"))
                .andExpect(jsonPath("$.data[1].data.messageId").value(42))
                .andExpect(jsonPath("$.data[0].userId").doesNotExist())
                .andExpect(jsonPath("$.data[0].sessionId").doesNotExist())
                .andExpect(jsonPath("$.data[0].checkpointKey").doesNotExist())
                .andExpect(jsonPath("$.data[0].payloadJson").doesNotExist())
                .andExpect(jsonPath("$.data[0].id").doesNotExist());

        verify(streamService).findOwned(KEY, USER_ID);
        verify(streamService).listEvents(KEY, USER_ID, 3, 50);
    }

    @Test
    void defaultsToAfterSeqZeroAndLimit200() throws Exception {
        stubOwned();
        when(streamService.listEvents(eq(KEY), eq(USER_ID), eq(0), eq(200))).thenReturn(List.of());

        mvc.perform(get("/api/checkpoints/{key}/events", KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data").isArray())
                .andExpect(jsonPath("$.data.length()").value(0));

        verify(streamService).listEvents(KEY, USER_ID, 0, 200);
    }

    @Test
    void nonPositiveLimitClampedToOne() throws Exception {
        stubOwned();
        when(streamService.listEvents(eq(KEY), eq(USER_ID), anyInt(), anyInt())).thenReturn(List.of());

        mvc.perform(get("/api/checkpoints/{key}/events", KEY).param("limit", "0"))
                .andExpect(status().isOk());
        mvc.perform(get("/api/checkpoints/{key}/events", KEY).param("limit", "-25"))
                .andExpect(status().isOk());

        verify(streamService, times(2)).listEvents(KEY, USER_ID, 0, 1);
    }

    @Test
    void oversizedLimitClampedTo500() throws Exception {
        stubOwned();
        when(streamService.listEvents(eq(KEY), eq(USER_ID), anyInt(), anyInt())).thenReturn(List.of());

        mvc.perform(get("/api/checkpoints/{key}/events", KEY).param("limit", "100000"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        verify(streamService).listEvents(KEY, USER_ID, 0, 500);
    }

    @Test
    void negativeAfterSeqClampedToZero() throws Exception {
        stubOwned();
        when(streamService.listEvents(eq(KEY), eq(USER_ID), anyInt(), anyInt())).thenReturn(List.of());

        mvc.perform(get("/api/checkpoints/{key}/events", KEY).param("afterSeq", "-7"))
                .andExpect(status().isOk());

        verify(streamService).listEvents(KEY, USER_ID, 0, 200);
    }

    @Test
    void invalidJsonPayloadFallsBackToRawString() throws Exception {
        stubOwned();
        AiCheckpointEvent broken = event(1, "token", "{not-valid-json",
                LocalDateTime.of(2026, 1, 2, 3, 4, 5));
        when(streamService.listEvents(eq(KEY), eq(USER_ID), eq(0), eq(200))).thenReturn(List.of(broken));

        mvc.perform(get("/api/checkpoints/{key}/events", KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].seq").value(1))
                .andExpect(jsonPath("$.data[0].data").value("{not-valid-json"));

        verify(streamService).listEvents(KEY, USER_ID, 0, 200);
    }
}
