package com.agent.platform.mvccontract;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.controller.EvalController;
import com.agent.platform.service.RagEvalService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.security.core.context.SecurityContextHolder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Contract tests for {@code /api/eval}: dataset/case Bean Validation 400s, run-parameter
 * passthrough, authenticated-user delegation (no IDOR), and BusinessException → 404 mapping.
 */
class EvalControllerMvcContractTest extends AbstractMvcContractTest {

    private RagEvalService evalService;

    @BeforeEach
    void setUpController() {
        evalService = mock(RagEvalService.class);
        mockMvc = buildMvc(new EvalController(evalService));
    }

    @Test
    void listDatasetsDelegatesToAuthenticatedUser() throws Exception {
        mockMvc.perform(get("/api/eval/datasets"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        ArgumentCaptor<Long> userIdCaptor = ArgumentCaptor.forClass(Long.class);
        verify(evalService).listDatasets(userIdCaptor.capture());
        assertThat(userIdCaptor.getValue()).isEqualTo(AUTH_USER_ID);
    }

    @Test
    void createDatasetValidDelegatesAuthenticatedUserAndCapturesDto() throws Exception {
        String body = """
                {"kbId":8,"name":"Java基准集","description":"RAG 评测"}
                """;

        mockMvc.perform(post("/api/eval/datasets").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        ArgumentCaptor<Long> userIdCaptor = ArgumentCaptor.forClass(Long.class);
        ArgumentCaptor<RagEvalService.CreateDatasetReq> reqCaptor =
                ArgumentCaptor.forClass(RagEvalService.CreateDatasetReq.class);
        verify(evalService).createDataset(userIdCaptor.capture(), reqCaptor.capture());
        assertThat(userIdCaptor.getValue()).isEqualTo(AUTH_USER_ID);
        assertThat(reqCaptor.getValue().getKbId()).isEqualTo(8L);
        assertThat(reqCaptor.getValue().getName()).isEqualTo("Java基准集");
    }

    @Test
    void createDatasetIgnoresForgedUserIdInBody() throws Exception {
        String body = """
                {"userId":999,"kbId":8,"name":"Java基准集"}
                """;

        mockMvc.perform(post("/api/eval/datasets").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        ArgumentCaptor<Long> userIdCaptor = ArgumentCaptor.forClass(Long.class);
        verify(evalService).createDataset(userIdCaptor.capture(), any(RagEvalService.CreateDatasetReq.class));
        assertThat(userIdCaptor.getValue()).isEqualTo(AUTH_USER_ID);
        assertThat(userIdCaptor.getValue()).isNotEqualTo(999L);
    }

    @Test
    void createDatasetBlankNameRejectedWith400AndServiceNeverCalled() throws Exception {
        String body = """
                {"kbId":8,"name":"   "}
                """;

        mockMvc.perform(post("/api/eval/datasets").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message", containsString("评测集名称")));

        verifyNoInteractions(evalService);
    }

    @Test
    void createDatasetNameExceedingMaxLengthRejectedWith400() throws Exception {
        String longName = "n".repeat(121);
        String body = "{\"kbId\":8,\"name\":\"" + longName + "\"}";

        mockMvc.perform(post("/api/eval/datasets").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));

        verifyNoInteractions(evalService);
    }

    @Test
    void addCaseValidDelegatesAuthenticatedUserAndDatasetId() throws Exception {
        String body = """
                {"query":"什么是 HashMap","expectedKeyword":"哈希表",
                 "expectedDocName":"java.doc","referenceAnswer":"数组加链表"}
                """;

        mockMvc.perform(post("/api/eval/datasets/12/cases").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        ArgumentCaptor<Long> userIdCaptor = ArgumentCaptor.forClass(Long.class);
        ArgumentCaptor<Long> datasetCaptor = ArgumentCaptor.forClass(Long.class);
        ArgumentCaptor<RagEvalService.AddCaseReq> reqCaptor =
                ArgumentCaptor.forClass(RagEvalService.AddCaseReq.class);
        verify(evalService).addCase(userIdCaptor.capture(), datasetCaptor.capture(), reqCaptor.capture());
        assertThat(userIdCaptor.getValue()).isEqualTo(AUTH_USER_ID);
        assertThat(datasetCaptor.getValue()).isEqualTo(12L);
        assertThat(reqCaptor.getValue().getQuery()).contains("HashMap");
    }

    @Test
    void addCaseBlankQueryRejectedWith400AndServiceNeverCalled() throws Exception {
        String body = """
                {"query":"","expectedKeyword":"哈希表"}
                """;

        mockMvc.perform(post("/api/eval/datasets/12/cases").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message", containsString("评测问题")));

        verifyNoInteractions(evalService);
    }

    @Test
    void runWithDefaultsDelegatesDefaultTopKThresholdAndRerank() throws Exception {
        mockMvc.perform(post("/api/eval/datasets/12/run"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        ArgumentCaptor<Long> userIdCaptor = ArgumentCaptor.forClass(Long.class);
        ArgumentCaptor<Long> datasetCaptor = ArgumentCaptor.forClass(Long.class);
        ArgumentCaptor<Integer> topKCaptor = ArgumentCaptor.forClass(Integer.class);
        ArgumentCaptor<Double> thresholdCaptor = ArgumentCaptor.forClass(Double.class);
        ArgumentCaptor<Boolean> rerankCaptor = ArgumentCaptor.forClass(Boolean.class);
        verify(evalService).runEvaluation(userIdCaptor.capture(), datasetCaptor.capture(),
                topKCaptor.capture(), thresholdCaptor.capture(), rerankCaptor.capture());
        assertThat(userIdCaptor.getValue()).isEqualTo(AUTH_USER_ID);
        assertThat(datasetCaptor.getValue()).isEqualTo(12L);
        assertThat(topKCaptor.getValue()).isEqualTo(5);
        assertThat(thresholdCaptor.getValue()).isEqualTo(0.25);
        assertThat(rerankCaptor.getValue()).isTrue();
    }

    @Test
    void runPassesExtremeQueryParametersThroughToServiceUnchanged() throws Exception {
        // Controller has no @Min/@Max on topK/threshold; bounds are enforced (clamped) in the service.
        mockMvc.perform(post("/api/eval/datasets/12/run")
                        .param("topK", "-3").param("threshold", "2.5").param("rerank", "false"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        ArgumentCaptor<Integer> topKCaptor = ArgumentCaptor.forClass(Integer.class);
        ArgumentCaptor<Double> thresholdCaptor = ArgumentCaptor.forClass(Double.class);
        ArgumentCaptor<Boolean> rerankCaptor = ArgumentCaptor.forClass(Boolean.class);
        verify(evalService).runEvaluation(any(), any(),
                topKCaptor.capture(), thresholdCaptor.capture(), rerankCaptor.capture());
        assertThat(topKCaptor.getValue()).isEqualTo(-3);
        assertThat(thresholdCaptor.getValue()).isEqualTo(2.5);
        assertThat(rerankCaptor.getValue()).isFalse();
    }

    @Test
    void seedJavaDelegatesAuthenticatedUserAndKbId() throws Exception {
        mockMvc.perform(post("/api/eval/datasets/seed-java").param("kbId", "8"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        ArgumentCaptor<Long> userIdCaptor = ArgumentCaptor.forClass(Long.class);
        ArgumentCaptor<Long> kbIdCaptor = ArgumentCaptor.forClass(Long.class);
        verify(evalService).seedJavaBenchmark(userIdCaptor.capture(), kbIdCaptor.capture());
        assertThat(userIdCaptor.getValue()).isEqualTo(AUTH_USER_ID);
        assertThat(kbIdCaptor.getValue()).isEqualTo(8L);
    }

    @Test
    void serviceNotFoundBusinessExceptionMappedTo404() throws Exception {
        when(evalService.addCase(any(), any(), any()))
                .thenThrow(new BusinessException(ErrorCode.NOT_FOUND, "评测集不存在"));

        mockMvc.perform(post("/api/eval/datasets/12/cases").contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"query":"q","expectedKeyword":"k"}
                                """))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404))
                .andExpect(jsonPath("$.message", containsString("评测集不存在")))
                .andExpect(jsonPath("$.stackTrace").doesNotExist());
    }

    @Test
    void unauthenticatedRequestReturns401AndServiceNeverCalled() throws Exception {
        SecurityContextHolder.clearContext();

        mockMvc.perform(get("/api/eval/datasets"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401));

        verifyNoInteractions(evalService);
    }
}
