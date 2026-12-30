package com.agent.platform.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * On startup, recovers documents left stuck in PENDING/PROCESSING by a previous crashed
 * or killed ingestion process. Marks them FAILED so they can be retried manually.
 * (Periodic reaping can be wired to a scheduler later without changing this component.)
 */
@Slf4j
@Component
public class KbDocumentRecoveryRunner implements ApplicationRunner {

    private final KnowledgeBaseService knowledgeBaseService;

    public KbDocumentRecoveryRunner(KnowledgeBaseService knowledgeBaseService) {
        this.knowledgeBaseService = knowledgeBaseService;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            int recovered = knowledgeBaseService.recoverStuckDocuments();
            if (recovered > 0) {
                log.warn("Startup RAG recovery: marked {} stuck document(s) as FAILED for retry", recovered);
            }
        } catch (Exception e) {
            log.warn("Startup RAG stuck-document recovery skipped: {}", e.getMessage());
        }
    }
}
