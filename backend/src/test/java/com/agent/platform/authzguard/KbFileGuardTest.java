package com.agent.platform.authzguard;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.agent.platform.entity.AiDocument;
import com.agent.platform.mapper.ChunkMapper;
import com.agent.platform.mapper.DocumentMapper;
import com.agent.platform.mapper.KnowledgeBaseMapper;
import com.agent.platform.service.DocumentParserService;
import com.agent.platform.service.HybridSearchFusion;
import com.agent.platform.service.KnowledgeBaseService;
import com.agent.platform.service.QdrantClientService;
import com.agent.platform.service.QwenEmbeddingService;
import com.agent.platform.service.QwenRerankService;
import com.agent.platform.service.TextChunker;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 知识库文件归属与文件名守卫回归：
 * <ul>
 *   <li>上传文件名剥离目录段 / 拒绝 `..` 穿越，落盘不得逃逸上传根目录；</li>
 *   <li>按 docId 读取切片 / 删除文档前先做归属校验，他人文档必须 403，且不得触发 DB / 向量删除。</li>
 * </ul>
 * 路径穿越的存储根目录前缀 backstop 在 {@link KnowledgeBaseService#uploadDocument} 内
 * （`savedPath.startsWith(dir)` 校验）；本测试锁定文件名校验与归属拦截两道防线。
 */
class KbFileGuardTest {

    private final DocumentParserService parserService = new DocumentParserService();

    @Test
    void traversalFilenamesAreReducedToBaseSegment() {
        assertEquals("evil.py", parserService.sanitizeFilename("../../evil.py"));
        assertEquals("evil.py", parserService.sanitizeFilename("..\\..\\evil.py"));
        assertEquals("evil.py", parserService.sanitizeFilename("/etc/evil.py"));
        assertEquals("report v2.1.txt", parserService.sanitizeFilename("uploads/report v2.1.txt"));
    }

    @Test
    void dotSegmentAndBlankFilenamesRejected() {
        assertThrows(BusinessException.class, () -> parserService.sanitizeFilename("evil.py/../../"));
        assertThrows(BusinessException.class, () -> parserService.sanitizeFilename("a..b.txt"));
        assertThrows(BusinessException.class, () -> parserService.sanitizeFilename(null));
        assertThrows(BusinessException.class, () -> parserService.sanitizeFilename("   "));
    }

    private record Wiring(KnowledgeBaseService service, DocumentMapper documentMapper,
                          ChunkMapper chunkMapper, QdrantClientService qdrantClient) {
    }

    private Wiring newWiring() {
        KnowledgeBaseMapper kbMapper = mock(KnowledgeBaseMapper.class);
        DocumentMapper documentMapper = mock(DocumentMapper.class);
        ChunkMapper chunkMapper = mock(ChunkMapper.class);
        QwenEmbeddingService embeddingService = mock(QwenEmbeddingService.class);
        QwenRerankService rerankService = mock(QwenRerankService.class);
        QdrantClientService qdrantClient = mock(QdrantClientService.class);
        KnowledgeBaseService self = mock(KnowledgeBaseService.class);
        KnowledgeBaseService service = new KnowledgeBaseService(kbMapper, documentMapper, chunkMapper, parserService,
                new TextChunker(), embeddingService, rerankService, qdrantClient, new HybridSearchFusion(),
                new SimpleMeterRegistry(), Runnable::run, self);
        return new Wiring(service, documentMapper, chunkMapper, qdrantClient);
    }

    private static AiDocument foreignDocument(Long id, Long ownerId) {
        AiDocument doc = new AiDocument();
        doc.setId(id);
        doc.setKbId(9L);
        doc.setUserId(ownerId);
        doc.setStoragePath("/data/kb/uploads/leaked.txt");
        return doc;
    }

    @Test
    void listChunksOfForeignDocumentRejectedBeforeTouchingChunks() {
        Wiring w = newWiring();
        when(w.documentMapper().selectById(50L)).thenReturn(foreignDocument(50L, 2L));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> w.service().listChunks(1L, 50L));
        assertEquals(ErrorCode.FORBIDDEN, ex.getErrorCode());
        verify(w.documentMapper(), never()).selectList(any());
        verify(w.chunkMapper(), never()).selectList(any());
    }

    @Test
    void deleteForeignDocumentRejectedBeforeDbAndVectorDeletion() {
        Wiring w = newWiring();
        when(w.documentMapper().selectById(51L)).thenReturn(foreignDocument(51L, 2L));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> w.service().deleteDocument(1L, 51L));
        assertEquals(ErrorCode.FORBIDDEN, ex.getErrorCode());
        verify(w.documentMapper(), never()).deleteById(anyLong());
        verify(w.chunkMapper(), never()).delete(any());
        verify(w.qdrantClient(), never()).deleteByDocId(anyLong(), anyLong());
    }
}
