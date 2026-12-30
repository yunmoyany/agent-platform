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
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;

/**
 * Quantitative RAG Evaluation Engine:
 * Benchmarks Pure Vector (Qdrant HNSW + Qwen v4) vs Lexical Keyword (MySQL) vs Hybrid RRF
 * on Recall@K (Hit Rate), MRR@K (Mean Reciprocal Rank), and Average Latency (ms).
 *
 * Fairness guarantee: alternates VECTOR-first and HYBRID-first per case index so neither
 * vector-using strategy systematically benefits from Redis query embedding cache warmup.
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

    /** 单次评测最多执行的用例数，超出则拒绝运行，避免 N 条用例 × 三路检索把 embedding / 检索资源打爆。 */
    static final int MAX_CASES_PER_RUN = 200;

    /** 全局并发评测槽位上限：同时在跑的评测任务数，超出即 429，避免请求线程被长同步评测占满。 */
    static final int MAX_CONCURRENT_RUNS = 2;

    /** In-flight evaluation guard: key = userId:datasetId (prevents concurrent duplicate runs). */
    private final Set<String> runningEvalKeys = ConcurrentHashMap.newKeySet();

    /** Fair global bound on in-flight heavy evaluation runs; non-blocking acquire so requests are rejected, not queued. */
    private final Semaphore evalConcurrency = new Semaphore(MAX_CONCURRENT_RUNS, true);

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
        if (req.getQuery() == null || req.getQuery().isBlank()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "评测问题不能为空");
        }
        if (req.getExpectedKeyword() == null || req.getExpectedKeyword().isBlank()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "期望命中关键词不能为空");
        }
        Long existing = caseMapper.selectCount(
                Wrappers.<AiEvalCase>lambdaQuery().eq(AiEvalCase::getDatasetId, ds.getId()));
        if (existing != null && existing >= MAX_CASES_PER_RUN) {
            throw new BusinessException(ErrorCode.BAD_REQUEST,
                    "评测集用例数已达上限（" + MAX_CASES_PER_RUN + " 条），请拆分评测集后再添加");
        }
        AiEvalCase c = new AiEvalCase();
        c.setDatasetId(ds.getId());
        c.setQuery(req.getQuery().trim());
        c.setExpectedKeyword(req.getExpectedKeyword().trim());
        c.setExpectedDocName(req.getExpectedDocName() == null || req.getExpectedDocName().isBlank()
                ? null : req.getExpectedDocName().trim());
        c.setReferenceAnswer(req.getReferenceAnswer() == null || req.getReferenceAnswer().isBlank()
                ? null : req.getReferenceAnswer().trim());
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
     * Generates a 24-case Java / Spring / MySQL / Redis / JVM / RAG benchmark dataset with ground-truth reference answers.
     */
    @Transactional(rollbackFor = Exception.class)
    public AiEvalDataset seedJavaBenchmark(Long userId, Long kbId) {
        requireOwnedKb(userId, kbId);
        List<JavaBenchmark.CaseSpec> specs = JavaBenchmark.cases();

        AiEvalDataset ds = new AiEvalDataset();
        ds.setUserId(userId);
        ds.setKbId(kbId);
        ds.setName("Java 全栈与 RAG 基准集（" + specs.size() + " 题）");
        ds.setDescription("覆盖集合、并发、JVM、Spring、MySQL、Redis 与 RAG 架构 24 道独立技术题及参考答案，支持导出纯答案语料并公平对比 Top-5 三路检索");
        ds.setCaseCount(0);
        datasetMapper.insert(ds);

        for (JavaBenchmark.CaseSpec spec : specs) {
            AiEvalCase c = new AiEvalCase();
            c.setDatasetId(ds.getId());
            c.setQuery(spec.query());
            c.setExpectedKeyword(spec.expectedKeyword());
            c.setReferenceAnswer(spec.referenceAnswer());
            caseMapper.insert(c);
        }
        refreshCaseCount(ds.getId());
        return datasetMapper.selectById(ds.getId());
    }

    public AiEvalRun runEvaluation(Long userId, Long datasetId, int topK, double threshold) {
        return runEvaluation(userId, datasetId, topK, threshold, false);
    }

    /**
     * Executes fair quantitative benchmark across VECTOR, KEYWORD, and HYBRID (or Two-Stage HYBRID_RERANK) modes.
     * Alternates VECTOR-first (even index) and HYBRID-first (odd index) to avoid Redis cache warmup bias.
     */
    public AiEvalRun runEvaluation(Long userId, Long datasetId, int topK, double threshold, boolean useRerank) {
        AiEvalDataset ds = requireOwnedDataset(userId, datasetId);
        String guardKey = userId + ":" + ds.getId();
        if (!runningEvalKeys.add(guardKey)) {
            throw new BusinessException(ErrorCode.CONFLICT, "该评测集正在运行中，请勿重复提交");
        }
        if (!evalConcurrency.tryAcquire()) {
            runningEvalKeys.remove(guardKey);
            throw new BusinessException(ErrorCode.TOO_MANY_REQUESTS, "评测服务繁忙，请稍后再试");
        }
        try {
            return doRunEvaluation(userId, ds, topK, threshold, useRerank);
        } finally {
            evalConcurrency.release();
            runningEvalKeys.remove(guardKey);
        }
    }

    private AiEvalRun doRunEvaluation(Long userId, AiEvalDataset ds, int topK, double threshold, boolean useRerank) {
        List<AiEvalCase> cases = caseMapper.selectList(
                Wrappers.<AiEvalCase>lambdaQuery()
                        .eq(AiEvalCase::getDatasetId, ds.getId())
                        .orderByAsc(AiEvalCase::getId));
        if (cases.isEmpty()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "该评测集暂无测试用例，请先添加用例或一键生成基准集");
        }
        if (cases.size() > MAX_CASES_PER_RUN) {
            throw new BusinessException(ErrorCode.BAD_REQUEST,
                    "单次评测用例数超过上限（" + MAX_CASES_PER_RUN + " 条），请拆分评测集后再运行");
        }

        int k = Math.max(1, Math.min(15, topK));
        double scoreThreshold = clampThreshold(threshold);
        List<Long> kbIds = List.of(ds.getKbId());

        int vHitCount = 0, kHitCount = 0, hHitCount = 0;
        double vMrrSum = 0, kMrrSum = 0, hMrrSum = 0;
        long vMsSum = 0, kMsSum = 0, hMsSum = 0;

        List<CaseResult> details = new ArrayList<>(cases.size());

        String hybridMode = useRerank ? "HYBRID_RERANK" : "HYBRID";

        for (int idx = 0; idx < cases.size(); idx++) {
            AiEvalCase c = cases.get(idx);
            List<HybridSearchFusion.FusedHit> vHits;
            List<HybridSearchFusion.FusedHit> hHits;
            long vMs, hMs;

            // Alternate execution order so VECTOR and HYBRID share cold/warm cache equally
            if (idx % 2 == 0) {
                long t1 = System.currentTimeMillis();
                vHits = kbService.search(userId, kbIds, c.getQuery(), k, scoreThreshold, "VECTOR");
                vMs = System.currentTimeMillis() - t1;

                long t3 = System.currentTimeMillis();
                hHits = kbService.search(userId, kbIds, c.getQuery(), k, scoreThreshold, hybridMode);
                hMs = System.currentTimeMillis() - t3;
            } else {
                long t3 = System.currentTimeMillis();
                hHits = kbService.search(userId, kbIds, c.getQuery(), k, scoreThreshold, hybridMode);
                hMs = System.currentTimeMillis() - t3;

                long t1 = System.currentTimeMillis();
                vHits = kbService.search(userId, kbIds, c.getQuery(), k, scoreThreshold, "VECTOR");
                vMs = System.currentTimeMillis() - t1;
            }

            long t2 = System.currentTimeMillis();
            List<HybridSearchFusion.FusedHit> kHits = kbService.search(userId, kbIds, c.getQuery(), k, 0.0, "KEYWORD");
            long kMs = System.currentTimeMillis() - t2;

            int vRank = findFirstMatchRank(vHits, c.getExpectedKeyword(), c.getExpectedDocName());
            int kRank = findFirstMatchRank(kHits, c.getExpectedKeyword(), c.getExpectedDocName());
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
        run.setThreshold(scoreThreshold);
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

        log.info("Fair RAG Eval completed [ds={}, n={}]: Recall@{} Vector={}% Keyword={}% Hybrid={}% | MRR Vector={} Keyword={} Hybrid={}",
                ds.getId(), n, k, run.getVectorRecall(), run.getKeywordRecall(), run.getHybridRecall(),
                run.getVectorMrr(), run.getKeywordMrr(), run.getHybridMrr());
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

    /**
     * Computes 1-based rank of the first retrieved hit matching the expected keyword and/or document name.
     * Returns 0 if both expectations are blank (prevents inflated hit rates).
     */
    public static int findFirstMatchRank(List<HybridSearchFusion.FusedHit> hits,
                                         String expectedKeyword, String expectedDocName) {
        if (hits == null || hits.isEmpty()) return 0;
        String kw = expectedKeyword == null ? "" : expectedKeyword.trim().toLowerCase();
        String doc = expectedDocName == null ? "" : expectedDocName.trim().toLowerCase();
        if (kw.isEmpty() && doc.isEmpty()) {
            return 0;
        }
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

    /** Clamps retrieval score threshold to [0, 1]; NaN/Inf treated as 0.0 so an out-of-range input cannot reach the search layer. */
    private double clampThreshold(double t) {
        if (Double.isNaN(t) || Double.isInfinite(t)) {
            return 0.0;
        }
        return Math.max(0.0, Math.min(1.0, t));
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
        @NotNull(message = "请选择目标知识库")
        private Long kbId;
        @NotBlank(message = "评测集名称不能为空")
        @Size(max = 120, message = "评测集名称最长 120 字符")
        private String name;
        @Size(max = 300, message = "描述最长 300 字符")
        private String description;
    }

    @Data
    public static class AddCaseReq {
        @NotBlank(message = "评测问题不能为空")
        @Size(max = 500, message = "评测问题最长 500 字符")
        private String query;
        @NotBlank(message = "期望命中关键词不能为空")
        @Size(max = 255, message = "关键词最长 255 字符")
        private String expectedKeyword;
        private String expectedDocName;
        private String referenceAnswer;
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
