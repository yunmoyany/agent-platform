package com.agent.platform.evalguard;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.entity.AiEvalCase;
import com.agent.platform.entity.AiEvalDataset;
import com.agent.platform.entity.AiEvalRun;
import com.agent.platform.entity.AiKnowledgeBase;
import com.agent.platform.mapper.EvalCaseMapper;
import com.agent.platform.mapper.EvalDatasetMapper;
import com.agent.platform.mapper.EvalRunMapper;
import com.agent.platform.mapper.KnowledgeBaseMapper;
import com.agent.platform.service.KnowledgeBaseService;
import com.agent.platform.service.RagEvalService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 评测模块归属越权（IDOR）回归：所有评测集 / 用例 / 运行记录 / 知识库引用都必须按
 * {@code SecurityUtils.currentUserId()} 归属校验，跨用户遍历 datasetId / kbId 必须 404，
 * 且不得触发任何 DB 写入或检索调用。
 */
class EvalOwnershipGuardTest {

    private final EvalDatasetMapper datasets = mock(EvalDatasetMapper.class);
    private final EvalCaseMapper cases = mock(EvalCaseMapper.class);
    private final EvalRunMapper runs = mock(EvalRunMapper.class);
    private final KnowledgeBaseMapper bases = mock(KnowledgeBaseMapper.class);
    private final KnowledgeBaseService kbService = mock(KnowledgeBaseService.class);
    private final RagEvalService service =
            new RagEvalService(datasets, cases, runs, bases, kbService, new ObjectMapper());

    private AiEvalDataset ownedBy(long userId) {
        AiEvalDataset ds = new AiEvalDataset();
        ds.setId(8L);
        ds.setUserId(userId);
        ds.setKbId(42L);
        return ds;
    }

    @Test
    void runEvaluationRejectsForeignUserDataset() {
        when(datasets.selectById(8L)).thenReturn(ownedBy(7L));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.runEvaluation(9L, 8L, 5, 0.25));
        assertEquals(ErrorCode.NOT_FOUND, ex.getErrorCode());
        verify(kbService, never()).search(anyLong(), any(), any(), anyInt(), anyDouble(), any());
        verify(runs, never()).insert(any(AiEvalRun.class));
    }

    @Test
    void addCaseRejectsForeignUserDataset() {
        when(datasets.selectById(8L)).thenReturn(ownedBy(7L));
        RagEvalService.AddCaseReq req = new RagEvalService.AddCaseReq();
        req.setQuery("Q");
        req.setExpectedKeyword("K");

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.addCase(9L, 8L, req));
        assertEquals(ErrorCode.NOT_FOUND, ex.getErrorCode());
        verify(cases, never()).insert(any(AiEvalCase.class));
    }

    @Test
    void listCasesRejectsForeignUserDataset() {
        when(datasets.selectById(8L)).thenReturn(ownedBy(7L));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.listCases(9L, 8L));
        assertEquals(ErrorCode.NOT_FOUND, ex.getErrorCode());
    }

    @Test
    void deleteCaseRejectsForeignUserDataset() {
        when(datasets.selectById(8L)).thenReturn(ownedBy(7L));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.deleteCase(9L, 8L, 1L));
        assertEquals(ErrorCode.NOT_FOUND, ex.getErrorCode());
        verify(cases, never()).delete(any());
    }

    @Test
    void deleteDatasetRejectsForeignUserDataset() {
        when(datasets.selectById(8L)).thenReturn(ownedBy(7L));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.deleteDataset(9L, 8L));
        assertEquals(ErrorCode.NOT_FOUND, ex.getErrorCode());
        verify(datasets, never()).deleteById(anyLong());
        verify(cases, never()).delete(any());
        verify(runs, never()).delete(any());
    }

    @Test
    void createDatasetRejectsForeignUserKb() {
        AiKnowledgeBase kb = new AiKnowledgeBase();
        kb.setId(42L);
        kb.setUserId(7L);
        when(bases.selectById(42L)).thenReturn(kb);

        RagEvalService.CreateDatasetReq req = new RagEvalService.CreateDatasetReq();
        req.setKbId(42L);
        req.setName("越权数据集");

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.createDataset(9L, req));
        assertEquals(ErrorCode.NOT_FOUND, ex.getErrorCode());
        verify(datasets, never()).insert(any(AiEvalDataset.class));
    }

    @Test
    void missingDatasetRejectedAsNotFound() {
        when(datasets.selectById(8L)).thenReturn(null);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.runEvaluation(9L, 8L, 5, 0.25));
        assertEquals(ErrorCode.NOT_FOUND, ex.getErrorCode());
    }
}
