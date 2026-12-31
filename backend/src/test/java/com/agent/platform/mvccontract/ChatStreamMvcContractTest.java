package com.agent.platform.mvccontract;

import com.agent.platform.controller.ChatController;
import com.agent.platform.service.ChatService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MvcResult;
import reactor.core.publisher.Flux;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * MVC contract tests for the resumable-stream endpoints on {@code /api/chat}:
 * <ul>
 *   <li>{@code GET /api/chat/stream?resumeCheckpointKey=&lastSeq=} — required query param,
 *       authenticated-user delegation, SSE content type.</li>
 *   <li>{@code POST /api/chat/stop} — Bean Validation on {@code checkpointKey}, authenticated-user
 *       delegation, {@code data.stopped} response shape.</li>
 * </ul>
 * {@link ChatService} is mocked so no real model stream / event log is started; only routing,
 * auth, validation and response shape are asserted here.
 */
class ChatStreamMvcContractTest extends AbstractMvcContractTest {

    private ChatService chatService;

    @BeforeEach
    void setUpController() {
        chatService = mock(ChatService.class);
        mockMvc = buildMvc(new ChatController(chatService));
    }

    // ------------------------------------------------------------------
    // Auth (401) contracts
    // ------------------------------------------------------------------

    @Test
    void unauthenticatedResumeStreamReturns401AndServiceNeverCalled() throws Exception {
        SecurityContextHolder.clearContext();

        mockMvc.perform(get("/api/chat/stream").param("resumeCheckpointKey", "ckpt-contract-001"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401));

        verifyNoInteractions(chatService);
    }

    @Test
    void unauthenticatedStopStreamReturns401AndServiceNeverCalled() throws Exception {
        SecurityContextHolder.clearContext();

        mockMvc.perform(post("/api/chat/stop").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"checkpointKey\":\"ckpt-contract-001\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401));

        verifyNoInteractions(chatService);
    }

    // ------------------------------------------------------------------
    // GET /api/chat/stream (resume) contracts
    // ------------------------------------------------------------------

    @Test
    void resumeStreamMissingCheckpointKeyParamReturns400AndServiceNeverCalled() throws Exception {
        // resumeCheckpointKey is a required @RequestParam: omission is a client error mapped by
        // GlobalExceptionHandler.handleMissingParameter to the standard Result shape (code 400).
        mockMvc.perform(get("/api/chat/stream"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message", containsString("缺少必填请求参数")));

        verifyNoInteractions(chatService);
    }

    @Test
    void resumeStreamInvalidLastSeqTypeReturns400AndServiceNeverCalled() throws Exception {
        mockMvc.perform(get("/api/chat/stream")
                        .param("resumeCheckpointKey", "ckpt-contract-001")
                        .param("lastSeq", "not-a-number"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));

        verifyNoInteractions(chatService);
    }

    @Test
    void resumeStreamDelegatesAuthenticatedUserKeyAndDefaultLastSeq() throws Exception {
        when(chatService.resumeStream(eq(AUTH_USER_ID), eq("ckpt-contract-001"), anyInt()))
                .thenReturn(singleSseEvent());

        MvcResult async = mockMvc.perform(get("/api/chat/stream")
                        .param("resumeCheckpointKey", "ckpt-contract-001"))
                .andExpect(request().asyncStarted())
                .andReturn();

        mockMvc.perform(asyncDispatch(async))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM));

        verify(chatService).resumeStream(AUTH_USER_ID, "ckpt-contract-001", 0);
    }

    @Test
    void resumeStreamForwardsExplicitLastSeqToService() throws Exception {
        when(chatService.resumeStream(eq(AUTH_USER_ID), eq("ckpt-contract-001"), anyInt()))
                .thenReturn(singleSseEvent());

        MvcResult async = mockMvc.perform(get("/api/chat/stream")
                        .param("resumeCheckpointKey", "ckpt-contract-001")
                        .param("lastSeq", "17"))
                .andExpect(request().asyncStarted())
                .andReturn();

        mockMvc.perform(asyncDispatch(async))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM));

        verify(chatService).resumeStream(AUTH_USER_ID, "ckpt-contract-001", 17);
    }

    private static Flux<ServerSentEvent<Object>> singleSseEvent() {
        return Flux.just(ServerSentEvent.<Object>builder().data("ok").event("meta").id("1").build());
    }

    // ------------------------------------------------------------------
    // POST /api/chat/stop contracts
    // ------------------------------------------------------------------

    @Test
    void stopStreamBlankCheckpointKeyRejectedWith400AndServiceNeverCalled() throws Exception {
        mockMvc.perform(post("/api/chat/stop").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"checkpointKey\":\"   \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message", containsString("checkpointKey 不能为空")));

        verifyNoInteractions(chatService);
    }

    @Test
    void stopStreamMissingCheckpointKeyRejectedWith400AndServiceNeverCalled() throws Exception {
        mockMvc.perform(post("/api/chat/stop").contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message", containsString("checkpointKey 不能为空")));

        verifyNoInteractions(chatService);
    }

    @Test
    void stopStreamTooLongCheckpointKeyRejectedWith400AndServiceNeverCalled() throws Exception {
        String longKey = "k".repeat(65);

        mockMvc.perform(post("/api/chat/stop").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"checkpointKey\":\"" + longKey + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message", containsString("checkpointKey 过长")));

        verifyNoInteractions(chatService);
    }

    @Test
    void stopStreamUnknownCheckpointKeyReturns200WithStoppedFalse() throws Exception {
        // Contract: stopping a key that is not live on this instance is not an error, it is a
        // successful no-op reported as data.stopped=false.
        when(chatService.stopStream(anyLong(), anyString())).thenReturn(false);

        mockMvc.perform(post("/api/chat/stop").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"checkpointKey\":\"ckpt-does-not-exist\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.stopped").value(false));

        verify(chatService).stopStream(AUTH_USER_ID, "ckpt-does-not-exist");
    }

    @Test
    void stopStreamLiveCheckpointKeyReturns200WithStoppedTrueAndAuthenticatedUser() throws Exception {
        when(chatService.stopStream(eq(AUTH_USER_ID), eq("ckpt-contract-001"))).thenReturn(true);

        mockMvc.perform(post("/api/chat/stop").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"userId\":999,\"checkpointKey\":\"ckpt-contract-001\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.stopped").value(true));

        // Forged userId in the body is ignored: the authenticated principal is always used.
        verify(chatService).stopStream(AUTH_USER_ID, "ckpt-contract-001");
    }
}
