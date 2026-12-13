package com.agent.platform.service;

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
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

/**
 * Quantitative RAG Evaluation Engine:
 * Benchmarks Pure Vector (Qdrant HNSW + Qwen v4) vs Lexical Keyword (MySQL) vs Hybrid RRF
 * on Recall@K (Hit Rate), MRR@K (Mean Reciprocal Rank), and Average Latency (ms).
 */
@Slf4j
@Service
public class RagEvalService {

    private final EvalDatasetMapper datasetMapper;
    private final EvalCaseMapper caseMapper;
    private final EvalRunMapper runMapper;
    private final KnowledgeBaseMapper kbMapper;
    private final KnowledgeBaseService kbService;
    private final ObjectMapper objectMapper;

    public RagEvalService(EvalDatasetMapper datasetMapper,
                          EvalCaseMapper caseMapper,
                          EvalRunMapper runMapper,
                          KnowledgeBaseMapper kbMapper,
                          KnowledgeBaseService kbService,
                          ObjectMapper objectMapper) {
        this.datasetMapper = datasetMapper;
        this.caseMapper = caseMapper;
        this.runMapper = runMapper;
        this.kbMapper = kbMapper;
        this.kbService = kbService;
        this.objectMapper = objectMapper;
    }

    public List<AiEvalDataset> listDatasets(Long userId) {
        return datasetMapper.selectList(
                Wrappers.<AiEvalDataset>lambdaQuery()
                        .eq(AiEvalDataset::getUserId, userId)
                        .orderByDesc(AiEvalDataset::getId));
    }

    public AiEvalDataset createDataset(Long userId, CreateDatasetReq req) {
        requireOwnedKb(userId, req.getKbId());
        AiEvalDataset ds = new AiEvalDataset();
        ds.setUserId(userId);
        ds.setKbId(req.getKbId());
        ds.setName(req.getName().trim());
        ds.setDescription(req.getDescription() == null ? "" : req.getDescription().trim());
        ds.setCaseCount(0);
        datasetMapper.insert(ds);
        return ds;
    }

    @Transactional(rollbackFor = Exception.class)
    public void deleteDataset(Long userId, Long datasetId) {
        AiEvalDataset ds = requireOwnedDataset(userId, datasetId);
        caseMapper.delete(Wrappers.<AiEvalCase>lambdaQuery().eq(AiEvalCase::getDatasetId, ds.getId()));
        runMapper.delete(Wrappers.<AiEvalRun>lambdaQuery().eq(AiEvalRun::getDatasetId, ds.getId()));
        datasetMapper.deleteById(ds.getId());
    }

    public List<AiEvalCase> listCases(Long userId, Long datasetId) {
        AiEvalDataset ds = requireOwnedDataset(userId, datasetId);
        return caseMapper.selectList(
                Wrappers.<AiEvalCase>lambdaQuery()
                        .eq(AiEvalCase::getDatasetId, ds.getId())
                        .orderByAsc(AiEvalCase::getId));
    }

    public AiEvalCase addCase(Long userId, Long datasetId, AddCaseReq req) {
        AiEvalDataset ds = requireOwnedDataset(userId, datasetId);
        AiEvalCase c = new AiEvalCase();
        c.setDatasetId(ds.getId());
        c.setQuery(req.getQuery().trim());
        c.setExpectedKeyword(req.getExpectedKeyword().trim());
        c.setExpectedDocName(req.getExpectedDocName());
        caseMapper.insert(c);
        refreshCaseCount(ds.getId());
        return c;
    }

    public void deleteCase(Long userId, Long datasetId, Long caseId) {
        AiEvalDataset ds = requireOwnedDataset(userId, datasetId);
        caseMapper.delete(Wrappers.<AiEvalCase>lambdaQuery()
                .eq(AiEvalCase::getId, caseId)
                .eq(AiEvalCase::getDatasetId, ds.getId()));
        refreshCaseCount(ds.getId());
    }

    /**
     * Generates a ready-to-run 10-case Java/DB/Spring RAG benchmark dataset for one-click evaluation.
     */
    @Transactional(rollbackFor = Exception.class)
    public AiEvalDataset seedJavaBenchmark(Long userId, Long kbId) {
        requireOwnedKb(userId, kbId);
        AiEvalDataset ds = new AiEvalDataset();
        ds.setUserId(userId);
        ds.setKbId(kbId);
        ds.setName("Java 核心面试与原理基准集（10 题）");
        ds.setDescription("覆盖 ArrayList、HashMap/ConcurrentHashMap、InnoDB B+ 树索引与 Spring @Transactional 原理，用于对比 Pure Vector vs Keyword vs Hybrid RRF");
        ds.setCaseCount(0);
        datasetMapper.insert(ds);

        List<String[]> samples = List.of(
                new String[]{"ArrayList 默认初始容量和扩容倍数是多少？", "1.5 倍"},
                new String[]{"ArrayList 和 LinkedList 随机访问的时间复杂度区别是什么？", "O(1)"},
                new String[]{"多线程遍历修改 ArrayList 会抛出什么异常？如何解决？", "ConcurrentModificationException"},
                new String[]{"JDK 8 中 HashMap 链表转红黑树的条件是什么？", "红黑树"},
                new String[]{"ConcurrentHashMap 在 JDK 8 如何保证线程安全且高并发？", "CAS"},
                new String[]{"InnoDB 引擎为什么使用 B+ 树索引？三层能存多少数据？", "B+ 树"},
                new String[]{"什么是聚簇索引和回表查询？为什么推荐自增主键而不是 UUID？", "页分裂"},
                new String[]{"联合索引的最左前缀原则是什么意思？", "最左前缀"},
                new String[]{"Spring @Transactional 默认对哪些异常回滚？", "RuntimeException"},
                new String[]{"Spring 事务失效有哪些经典场景？", "自调用"}
        );

        for (String[] s : samples) {
            AiEvalCase c = new AiEvalCase();
            c.setDatasetId(ds.getId());
            c.setQuery(s[0]);
            c.setExpectedKeyword(s[1]);
            caseMapper.insert(c);
        }
        refreshCaseCount(ds.getId());
        return datasetMapper.selectById(ds.getId());
    }

    /**
     * Executes full quantitative benchmark across VECTOR, KEYWORD, and HYBRID modes.
     */
    public AiEvalRun runEvaluation(Long userId, Long datasetId, int topK, double threshold) {
        AiEvalDataset ds = requireOwnedDataset(userId, datasetId);
        List<AiEvalCase> cases = caseMapper.selectList(
                Wrappers.<AiEvalCase>lambdaQuery()
                        .eq(AiEvalCase::getDatasetId, ds.getId())
                        .orderByAsc(AiEvalCase::getId));
        if (cases.isEmpty()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "该评测集暂无测试用例，请先添加用例或一键生成基准集");
        }

        int k = Math.max(1, Math.min(15, topK));
        List<Long> kbIds = List.of(ds.getKbId());

        int vHitCount = 0, kHitCount = 0, hHitCount = 0;
        double vMrrSum = 0, kMrrSum = 0, hMrrSum = 0;
        long vMsSum = 0, kMsSum = 0, hMsSum = 0;

        List<CaseResult> details = new ArrayList<>(cases.size());

        for (AiEvalCase c : cases) {
            long t1 = System.currentTimeMillis();
            List<HybridSearchFusion.FusedHit> vHits = kbService.search(userId, kbIds, c.getQuery(), k, threshold, "VECTOR");
            long vMs = System.currentTimeMillis() - t1;
            int vRank = findFirstMatchRank(vHits, c.getExpectedKeyword(), c.getExpectedDocName());

            long t2 = System.currentTimeMillis();
            List<HybridSearchFusion.FusedHit> kHits = kbService.search(userId, kbIds, c.getQuery(), k, 0.0, "KEYWORD");
            long kMs = System.currentTimeMillis() - t2;
            int kRank = findFirstMatchRank(kHits, c.getExpectedKeyword(), c.getExpectedDocName());

            long t3 = System.currentTimeMillis();
            List<HybridSearchFusion.FusedHit> hHits = kbService.search(userId, kbIds, c.getQuery(), k, threshold, "HYBRID");
            long hMs = System.currentTimeMillis() - t3;
            int hRank = findFirstMatchRank(hHits, c.getExpectedKeyword(), c.getExpectedDocName());

            if (vRank > 0) { vHitCount++; vMrrSum += 1.0 / vRank; }
            if (kRank > 0) { kHitCount++; kMrrSum += 1.0 / kRank; }
            if (hRank > 0) { hHitCount++; hMrrSum += 1.0 / hRank; }
            vMsSum += vMs;
            kMsSum += kMs;
            hMsSum += hMs;

            String topSnippet = hHits.isEmpty() ? "" : truncate(hHits.get(0).getContent(), 120);
            details.add(new CaseResult(
                    c.getId(), c.getQuery(), c.getExpectedKeyword(),
                    vRank, kRank, hRank, vMs, kMs, hMs, topSnippet
            ));
        }

        int n = cases.size();
        AiEvalRun run = new AiEvalRun();
        run.setUserId(userId);
        run.setDatasetId(ds.getId());
        run.setKbId(ds.getKbId());
        run.setTopK(k);
        run.setThreshold(threshold);
        run.setTotalCases(n);
        run.setVectorRecall(pct(vHitCount, n));
        run.setKeywordRecall(pct(kHitCount, n));
        run.setHybridRecall(pct(hHitCount, n));
        run.setVectorMrr(round4(vMrrSum / n));
        run.setKeywordMrr(round4(kMrrSum / n));
        run.setHybridMrr(round4(hMrrSum / n));
        run.setVectorAvgMs(vMsSum / n);
        run.setKeywordAvgMs(kMsSum / n);
        run.setHybridAvgMs(hMsSum / n);
        try {
            run.setDetailsJson(objectMapper.writeValueAsString(details));
        } catch (Exception e) {
            run.setDetailsJson("[]");
        }
        runMapper.insert(run);

        log.info("RAG Eval completed [ds={}, n={}]: Recall@K Vector={}% Keyword={}% Hybrid={}% | MRR Vector={} Hybrid={}",
                ds.getId(), n, run.getVectorRecall(), run.getKeywordRecall(), run.getHybridRecall(),
                run.getVectorMrr(), run.getHybridMrr());
        return run;
    }

    public List<AiEvalRun> listRuns(Long userId, Long datasetId) {
        var q = Wrappers.<AiEvalRun>lambdaQuery()
                .eq(AiEvalRun::getUserId, userId)
                .orderByDesc(AiEvalRun::getId)
                .last("LIMIT 30");
        if (datasetId != null) {
            q.eq(AiEvalRun::getDatasetId, datasetId);
        }
        return runMapper.selectList(q);
    }

    public static int findFirstMatchRank(List<HybridSearchFusion.FusedHit> hits,
                                         String expectedKeyword, String expectedDocName) {
        if (hits == null || hits.isEmpty()) return 0;
        String kw = expectedKeyword == null ? "" : expectedKeyword.trim().toLowerCase();
        String doc = expectedDocName == null ? "" : expectedDocName.trim().toLowerCase();
        for (int i = 0; i < hits.size(); i++) {
            HybridSearchFusion.FusedHit h = hits.get(i);
            boolean kwMatch = kw.isEmpty() || (h.getContent() != null && h.getContent().toLowerCase().contains(kw));
            boolean docMatch = doc.isEmpty() || (h.getFilename() != null && h.getFilename().toLowerCase().contains(doc));
            if (kwMatch && docMatch) {
                return i + 1;
            }
        }
        return 0;
    }

    private double pct(int hits, int total) {
        return Math.round((hits * 1000.0) / total) / 10.0;
    }

    private double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }

    private String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }

    private void refreshCaseCount(Long datasetId) {
        Long cnt = caseMapper.selectCount(Wrappers.<AiEvalCase>lambdaQuery().eq(AiEvalCase::getDatasetId, datasetId));
        AiEvalDataset patch = new AiEvalDataset();
        patch.setId(datasetId);
        patch.setCaseCount(cnt == null ? 0 : cnt.intValue());
        datasetMapper.updateById(patch);
    }

    private AiKnowledgeBase requireOwnedKb(Long userId, Long kbId) {
        AiKnowledgeBase kb = kbMapper.selectById(kbId);
        if (kb == null || !kb.getUserId().equals(userId)) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "知识库不存在或无权访问");
        }
        return kb;
    }

    private AiEvalDataset requireOwnedDataset(Long userId, Long datasetId) {
        AiEvalDataset ds = datasetMapper.selectById(datasetId);
        if (ds == null || !ds.getUserId().equals(userId)) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "评测集不存在或无权访问");
        }
        return ds;
    }

    @Data
    public static class CreateDatasetReq {
        private Long kbId;
        private String name;
        private String description;
    }

    @Data
    public static class AddCaseReq {
        private String query;
        private String expectedKeyword;
        private String expectedDocName;
    }

    @Data
    @AllArgsConstructor
    public static class CaseResult {
        private Long caseId;
        private String query;
        private String expectedKeyword;
        private int vectorRank;
        private int keywordRank;
        private int hybridRank;
        private long vectorMs;
        private long keywordMs;
        private long hybridMs;
        private String topSnippet;
    }
}
