package com.agent.platform.mvccontract;

import com.agent.platform.controller.AgentController;
import com.agent.platform.controller.KbController;
import com.agent.platform.service.AgentService;
import com.agent.platform.service.KnowledgeBaseService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * <p><strong>KNOWN BASELINE DEFECTS — these tests intentionally assert the ideal client-error
 * mapping and currently FAIL on the baseline.</strong> They are kept as executable regression
 * reproduction so the fix is obvious once the global advice gains dedicated handlers.
 *
 * <p>Observed baseline behavior: {@link com.agent.platform.common.GlobalExceptionHandler} only
 * handles {@code MethodArgumentNotValidException}, {@code ConstraintViolationException},
 * {@code IllegalArgumentException} and a few Spring security exceptions. The following malformed
 * client inputs fall through to the generic {@code Exception} handler and are returned as HTTP
 * 500 with a generic internal-error message, instead of HTTP 400:
 * <ul>
 *   <li>{@code HttpMessageNotReadableException} — JSON body type mismatch (e.g. a String for an
 *       Integer field).</li>
 *   <li>{@code MissingServletRequestPartException} — required multipart part {@code file} absent.</li>
 * </ul>
 * (Two related cases — {@code MethodArgumentTypeMismatchException} on path variable / request
 * parameter conversion, e.g. {@code page=abc} or {@code /agents/abc} — also map to 500 on baseline
 * and are recorded in the contract-test report rather than as failing tests.)
 *
 * <p>Recommended fix: add {@code @ExceptionHandler} methods for these exception types in
 * {@code GlobalExceptionHandler} returning 400 with the {@code Result.fail(BAD_REQUEST, ...)} shape,
 * mirroring the existing validation advice.
 */
class MalformedInputMappingDefectContractTest extends AbstractMvcContractTest {

    private AgentService agentService;
    private KnowledgeBaseService kbService;

    @BeforeEach
    void setUpControllers() {
        agentService = mock(AgentService.class);
        kbService = mock(KnowledgeBaseService.class);
        mockMvc = buildMvc(new AgentController(agentService), new KbController(kbService));
    }

    @Test
    void jsonBodyTypeMismatchShouldBe400Not500() throws Exception {
        // ragTopK is Integer; sending a non-numeric String must be a client error (400), not 500.
        String body = "{\"name\":\"x\",\"providerId\":7,\"ragTopK\":\"not-a-number\"}";

        mockMvc.perform(post("/api/agents").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));

        verifyNoInteractions(agentService);
    }

    @Test
    void missingRequiredMultipartPartShouldBe400Not500() throws Exception {
        // The upload endpoint requires the multipart part named "file"; omitting it must be 400.
        mockMvc.perform(multipart("/api/kb/bases/8/upload"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));

        verifyNoInteractions(kbService);
    }
}
