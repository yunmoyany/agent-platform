package com.agent.platform.controller;

import com.agent.platform.common.Result;
import com.agent.platform.entity.AiChunk;
import com.agent.platform.entity.AiDocument;
import com.agent.platform.entity.AiKnowledgeBase;
import com.agent.platform.security.SecurityUtils;
import com.agent.platform.service.HybridSearchFusion;
import com.agent.platform.service.KnowledgeBaseService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.List;

@RestController
@RequestMapping("/api/kb")
public class KbController {

    private final KnowledgeBaseService kbService;

    public KbController(KnowledgeBaseService kbService) {
        this.kbService = kbService;
    }

    @GetMapping("/bases")
    public Result<List<AiKnowledgeBase>> listBases() {
        return Result.ok(kbService.listKbs(SecurityUtils.currentUserId()));
    }

    @PostMapping("/bases")
    public Result<AiKnowledgeBase> createBase(@Valid @RequestBody KnowledgeBaseService.SaveKbReq req) {
        return Result.ok(kbService.createKb(SecurityUtils.currentUserId(), req));
    }

    @DeleteMapping("/bases/{kbId}")
    public Result<Void> deleteBase(@PathVariable Long kbId) {
        kbService.deleteKb(SecurityUtils.currentUserId(), kbId);
        return Result.ok();
    }

    @PostMapping("/bases/{kbId}/upload")
    public Result<AiDocument> upload(@PathVariable Long kbId,
                                     @RequestParam("file") MultipartFile file) throws IOException {
        return Result.ok(kbService.uploadDocument(SecurityUtils.currentUserId(), kbId, file));
    }

    @GetMapping("/documents")
    public Result<List<AiDocument>> listDocs(@RequestParam(value = "kbId", required = false) Long kbId) {
        return Result.ok(kbService.listDocuments(SecurityUtils.currentUserId(), kbId));
    }

    @GetMapping("/documents/{docId}/chunks")
    public Result<List<AiChunk>> listChunks(@PathVariable Long docId) {
        return Result.ok(kbService.listChunks(SecurityUtils.currentUserId(), docId));
    }

    @PostMapping("/documents/{docId}/retry")
    public Result<AiDocument> retryDoc(@PathVariable Long docId) {
        return Result.ok(kbService.retryDocument(SecurityUtils.currentUserId(), docId));
    }

    @DeleteMapping("/documents/{docId}")
    public Result<Void> deleteDoc(@PathVariable Long docId) {
        kbService.deleteDocument(SecurityUtils.currentUserId(), docId);
        return Result.ok();
    }

    @GetMapping("/search")
    public Result<List<HybridSearchFusion.FusedHit>> search(
            @RequestParam("q") String q,
            @RequestParam(value = "kbIds", required = false) List<Long> kbIds,
            @RequestParam(value = "topK", defaultValue = "5") int topK,
            @RequestParam(value = "threshold", defaultValue = "0.35") double threshold,
            @RequestParam(value = "mode", defaultValue = "HYBRID_RERANK") String mode) {
        return Result.ok(kbService.search(SecurityUtils.currentUserId(), kbIds, q, topK, threshold, mode));
    }
}
