package com.agent.platform.mvccontract;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.controller.KbController;
import com.agent.platform.service.KnowledgeBaseService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.multipart.MultipartFile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Contract tests for {@code /api/kb}: base creation validation, multipart upload delegation
 * (including empty 0-byte file passthrough), authenticated-user delegation, and exception mapping.
 */
class KbControllerMvcContractTest extends AbstractMvcContractTest {

    private KnowledgeBaseService kbService;

    @BeforeEach
    void setUpController() {
        kbService = mock(KnowledgeBaseService.class);
        mockMvc = buildMvc(new KbController(kbService));
    }

    @Test
    void listBasesDelegatesToAuthenticatedUser() throws Exception {
        mockMvc.perform(get("/api/kb/bases"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        ArgumentCaptor<Long> userIdCaptor = ArgumentCaptor.forClass(Long.class);
        verify(kbService).listKbs(userIdCaptor.capture());
        assertThat(userIdCaptor.getValue()).isEqualTo(AUTH_USER_ID);
    }

    @Test
    void createBaseValidDelegatesAuthenticatedUserAndCapturesDto() throws Exception {
        String body = """
                {"name":"我的知识库","description":"技术资料","chunkSize":500,"chunkOverlap":50}
                """;

        mockMvc.perform(post("/api/kb/bases").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        ArgumentCaptor<Long> userIdCaptor = ArgumentCaptor.forClass(Long.class);
        ArgumentCaptor<KnowledgeBaseService.SaveKbReq> reqCaptor =
                ArgumentCaptor.forClass(KnowledgeBaseService.SaveKbReq.class);
        verify(kbService).createKb(userIdCaptor.capture(), reqCaptor.capture());
        assertThat(userIdCaptor.getValue()).isEqualTo(AUTH_USER_ID);
        assertThat(reqCaptor.getValue().getName()).isEqualTo("我的知识库");
        assertThat(reqCaptor.getValue().getChunkSize()).isEqualTo(500);
    }

    @Test
    void createBaseIgnoresForgedUserIdInBody() throws Exception {
        String body = """
                {"userId":999,"name":"我的知识库"}
                """;

        mockMvc.perform(post("/api/kb/bases").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        ArgumentCaptor<Long> userIdCaptor = ArgumentCaptor.forClass(Long.class);
        verify(kbService).createKb(userIdCaptor.capture(), any(KnowledgeBaseService.SaveKbReq.class));
        assertThat(userIdCaptor.getValue()).isEqualTo(AUTH_USER_ID);
        assertThat(userIdCaptor.getValue()).isNotEqualTo(999L);
    }

    @Test
    void createBaseBlankNameRejectedWith400AndServiceNeverCalled() throws Exception {
        String body = """
                {"name":"   "}
                """;

        mockMvc.perform(post("/api/kb/bases").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message", containsString("知识库名称")));

        verifyNoInteractions(kbService);
    }

    @Test
    void uploadValidMultipartDelegatesAuthenticatedUserKbIdAndFile() throws Exception {
        MockMultipartFile file = new MockMultipartFile(
                "file", "spring-notes.txt", "text/plain", "Spring 文档内容".getBytes());

        mockMvc.perform(multipart("/api/kb/bases/8/upload").file(file))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        ArgumentCaptor<Long> userIdCaptor = ArgumentCaptor.forClass(Long.class);
        ArgumentCaptor<Long> kbIdCaptor = ArgumentCaptor.forClass(Long.class);
        ArgumentCaptor<MultipartFile> fileCaptor = ArgumentCaptor.forClass(MultipartFile.class);
        verify(kbService).uploadDocument(userIdCaptor.capture(), kbIdCaptor.capture(), fileCaptor.capture());
        assertThat(userIdCaptor.getValue()).isEqualTo(AUTH_USER_ID);
        assertThat(kbIdCaptor.getValue()).isEqualTo(8L);
        assertThat(fileCaptor.getValue().getOriginalFilename()).isEqualTo("spring-notes.txt");
        assertThat(fileCaptor.getValue().getSize()).isGreaterThan(0);
    }

    @Test
    void uploadEmptyZeroByteFileStillDelegatesToService() throws Exception {
        // Empty file is not rejected by the controller; the service decides how to handle a 0-byte doc.
        MockMultipartFile empty = new MockMultipartFile(
                "file", "empty.txt", "text/plain", new byte[0]);

        mockMvc.perform(multipart("/api/kb/bases/8/upload").file(empty))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        ArgumentCaptor<MultipartFile> fileCaptor = ArgumentCaptor.forClass(MultipartFile.class);
        verify(kbService).uploadDocument(any(), any(), fileCaptor.capture());
        assertThat(fileCaptor.getValue().getSize()).isZero();
    }

    @Test
    void serviceForbiddenBusinessExceptionMappedTo403() throws Exception {
        when(kbService.uploadDocument(any(), any(), any()))
                .thenThrow(new BusinessException(ErrorCode.FORBIDDEN, "无权操作该知识库"));

        MockMultipartFile file = new MockMultipartFile(
                "file", "doc.txt", "text/plain", "data".getBytes());

        mockMvc.perform(multipart("/api/kb/bases/8/upload").file(file))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(403))
                .andExpect(jsonPath("$.message", containsString("无权")))
                .andExpect(jsonPath("$.stackTrace").doesNotExist());
    }

    @Test
    void unauthenticatedRequestReturns401AndServiceNeverCalled() throws Exception {
        SecurityContextHolder.clearContext();

        mockMvc.perform(get("/api/kb/bases"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401));

        verifyNoInteractions(kbService);
    }
}
