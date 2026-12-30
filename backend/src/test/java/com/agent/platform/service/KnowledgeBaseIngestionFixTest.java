package com.agent.platform.service;

import com.agent.platform.common.BusinessException;
import com.agent.platform.entity.AiDocument;
import com.agent.platform.entity.AiKnowledgeBase;
import com.agent.platform.mapper.ChunkMapper;
import com.agent.platform.mapper.DocumentMapper;
import com.agent.platform.mapper.KnowledgeBaseMapper;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.web.multipart.MultipartFile;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;

/**
 * KB-01/02: retry CAS conflict guard, stuck-document recovery, and cleanup-before-retry ordering.
 */
class KnowledgeBaseIngestionFixTest {

    private final KnowledgeBaseMapper kbMapper = mock(KnowledgeBaseMapper.class);
    private final DocumentMapper documentMapper = mock(DocumentMapper.class);
    private final ChunkMapper chunkMapper = mock(ChunkMapper.class);
    private final DocumentParserService parserService = mock(DocumentParserService.class);
    private final TextChunker textChunker = new TextChunker();
    private final QwenEmbeddingService embeddingService = mock(QwenEmbeddingService.class);
    private final QwenRerankService rerankService = mock(QwenRerankService.class);
    private final QdrantClientService qdrantClient = mock(QdrantClientService.class);
    private final HybridSearchFusion fusion = new HybridSearchFusion();
    private final KnowledgeBaseService self = mock(KnowledgeBaseService.class);

    @BeforeAll
    static void initMybatisPlusLambdaCache() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiDocument.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiKnowledgeBase.class);
    }

    private KnowledgeBaseService newService() {
        return new KnowledgeBaseService(kbMapper, documentMapper, chunkMapper, parserService, textChunker,
                embeddingService, rerankService, qdrantClient, fusion, null, new ThreadPoolTaskExecutor(), self);
    }

    @Test
    void retryWhileProcessingIsRejectedWithConflict(@TempDir Path tempDir) {
        AiKnowledgeBase kb = new AiKnowledgeBase();
        kb.setId(42L);
        kb.setUserId(7L);
        kb.setChunkSize(450);
        kb.setChunkOverlap(80);
        when(kbMapper.selectById(42L)).thenReturn(kb);

        Path file = tempDir.resolve("a.pdf");
        try {
            java.nio.file.Files.writeString(file, "x");
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        AiDocument doc = new AiDocument();
        doc.setId(1L);
        doc.setUserId(7L);
        doc.setKbId(42L);
        doc.setStatus("PROCESSING");
        doc.setStoragePath(file.toString());
        when(documentMapper.selectById(1L)).thenReturn(doc);

        BusinessException ex = assertThrows(BusinessException.class, () -> newService().retryDocument(7L, 1L));
        assertEquals("CONFLICT", ex.getErrorCode().name());
        verifyNoInteractions(qdrantClient);
        verify(chunkMapper, never()).delete(any());
    }

    @Test
    void recoverStuckDocumentsMarksOldOnesFailed() {
        AiDocument stuck = new AiDocument();
        stuck.setId(9L);
        stuck.setUserId(7L);
        stuck.setStatus("PROCESSING");
        when(documentMapper.selectList(any())).thenReturn(List.of(stuck));

        int recovered = newService().recoverStuckDocuments();
        assertEquals(1, recovered);
        verify(documentMapper).updateById(argThat((AiDocument d) -> "FAILED".equals(d.getStatus()) && d.getErrorMessage() != null));
    }

    @Test
    void mysqlInsertFailureCompensatesQdrantVectors() throws Exception {
        AiDocument doc = new AiDocument();
        doc.setId(5L);
        doc.setUserId(7L);
        doc.setKbId(42L);
        doc.setFileType("txt");
        doc.setFilename("x.txt");
        doc.setStoragePath("x.txt");
        doc.setStatus("PENDING");
        when(documentMapper.selectById(5L)).thenReturn(doc);
        when(documentMapper.update(any(), any())).thenReturn(1);
        when(parserService.parseText(any(), any())).thenReturn("hello world content");
        when(embeddingService.embedBatch(anyList())).thenReturn(List.of(List.of(0.1, 0.2)));
        when(chunkMapper.insert(anyCollection()))
                .thenThrow(new RuntimeException("db down"));

        newService().processDocumentAsync(5L, 450, 80, 0L);

        // Compensation: Qdrant points written just before the MySQL failure must be removed.
        verify(qdrantClient).deleteByDocId(7L, 5L);
        verify(documentMapper).updateById(argThat((AiDocument d) -> "FAILED".equals(d.getStatus())));
    }

    @Test
    void retryCleansPreviousVectorsAndChunksBeforeRedispatch(@TempDir Path tempDir) {
        AiKnowledgeBase kb = new AiKnowledgeBase();
        kb.setId(42L);
        kb.setUserId(7L);
        kb.setChunkSize(450);
        kb.setChunkOverlap(80);
        when(kbMapper.selectById(42L)).thenReturn(kb);

        Path file = tempDir.resolve("a.pdf");
        try {
            java.nio.file.Files.writeString(file, "x");
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        AiDocument doc = new AiDocument();
        doc.setId(2L);
        doc.setUserId(7L);
        doc.setKbId(42L);
        doc.setStatus("FAILED");
        doc.setStoragePath(file.toString());
        when(documentMapper.selectById(2L)).thenReturn(doc);
        // CAS claim succeeds
        when(documentMapper.update(any(), any())).thenReturn(1);
        when(documentMapper.selectById(2L)).thenReturn(doc);

        newService().retryDocument(7L, 2L);

        // Idempotent cleanup runs before the async re-ingestion dispatch.
        verify(qdrantClient).deleteByDocId(7L, 2L);
        verify(chunkMapper).delete(any());
        verify(self).processDocumentAsync(eq(2L), anyInt(), anyInt(), anyLong());
    }

    @Test
    void uploadRejectsEmptyAndTooLargeFile() {
        AiKnowledgeBase kb = new AiKnowledgeBase();
        kb.setId(42L);
        kb.setUserId(7L);
        when(kbMapper.selectById(42L)).thenReturn(kb);

        MultipartFile empty = mock(MultipartFile.class);
        when(empty.isEmpty()).thenReturn(true);
        BusinessException emptyEx = assertThrows(BusinessException.class,
                () -> newService().uploadDocument(7L, 42L, empty));
        assertEquals("BAD_REQUEST", emptyEx.getErrorCode().name());

        MultipartFile big = mock(MultipartFile.class);
        when(big.isEmpty()).thenReturn(false);
        when(big.getSize()).thenReturn(50L * 1024 * 1024 + 1);
        when(big.getOriginalFilename()).thenReturn("a.txt");
        BusinessException bigEx = assertThrows(BusinessException.class,
                () -> newService().uploadDocument(7L, 42L, big));
        assertEquals("BAD_REQUEST", bigEx.getErrorCode().name());
        verifyNoInteractions(chunkMapper);
    }
}
