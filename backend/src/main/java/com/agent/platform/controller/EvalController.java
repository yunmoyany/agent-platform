package com.agent.platform.controller;

import com.agent.platform.common.Result;
import com.agent.platform.entity.AiEvalCase;
import com.agent.platform.entity.AiEvalDataset;
import com.agent.platform.entity.AiEvalRun;
import com.agent.platform.security.SecurityUtils;
import com.agent.platform.service.RagEvalService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/eval")
public class EvalController {

    private final RagEvalService evalService;

    public EvalController(RagEvalService evalService) {
        this.evalService = evalService;
    }

    @GetMapping("/datasets")
    public Result<List<AiEvalDataset>> listDatasets() {
        return Result.ok(evalService.listDatasets(SecurityUtils.currentUserId()));
    }

    @PostMapping("/datasets")
    public Result<AiEvalDataset> createDataset(@Valid @RequestBody RagEvalService.CreateDatasetReq req) {
        return Result.ok(evalService.createDataset(SecurityUtils.currentUserId(), req));
    }

    @PostMapping("/datasets/seed-java")
    public Result<AiEvalDataset> seedJava(@RequestParam("kbId") Long kbId) {
        return Result.ok(evalService.seedJavaBenchmark(SecurityUtils.currentUserId(), kbId));
    }

    @DeleteMapping("/datasets/{id}")
    public Result<Void> deleteDataset(@PathVariable Long id) {
        evalService.deleteDataset(SecurityUtils.currentUserId(), id);
        return Result.ok();
    }

    @GetMapping("/datasets/{id}/cases")
    public Result<List<AiEvalCase>> listCases(@PathVariable Long id) {
        return Result.ok(evalService.listCases(SecurityUtils.currentUserId(), id));
    }

    @PostMapping("/datasets/{id}/cases")
    public Result<AiEvalCase> addCase(@PathVariable Long id, @Valid @RequestBody RagEvalService.AddCaseReq req) {
        return Result.ok(evalService.addCase(SecurityUtils.currentUserId(), id, req));
    }

    @DeleteMapping("/datasets/{id}/cases/{caseId}")
    public Result<Void> deleteCase(@PathVariable Long id, @PathVariable Long caseId) {
        evalService.deleteCase(SecurityUtils.currentUserId(), id, caseId);
        return Result.ok();
    }

    @PostMapping("/datasets/{id}/run")
    public Result<AiEvalRun> run(
            @PathVariable Long id,
            @RequestParam(value = "topK", defaultValue = "5") int topK,
            @RequestParam(value = "threshold", defaultValue = "0.25") double threshold,
            @RequestParam(value = "rerank", defaultValue = "true") boolean rerank) {
        return Result.ok(evalService.runEvaluation(SecurityUtils.currentUserId(), id, topK, threshold, rerank));
    }

    @GetMapping("/runs")
    public Result<List<AiEvalRun>> listRuns(@RequestParam(value = "datasetId", required = false) Long datasetId) {
        return Result.ok(evalService.listRuns(SecurityUtils.currentUserId(), datasetId));
    }
}
