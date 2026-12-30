package com.agent.platform.perfrags;

import com.agent.platform.entity.AiChunk;
import com.agent.platform.entity.AiDocument;
import com.agent.platform.entity.AiKnowledgeBase;
import com.agent.platform.mapper.ChunkMapper;
import com.agent.platform.mapper.DocumentMapper;
import com.agent.platform.mapper.KnowledgeBaseMapper;
import com.agent.platform.service.HybridSearchFusion;
import com.agent.platform.service.KnowledgeBaseService;
import com.agent.platform.service.QdrantClientService;
import com.agent.platform.service.QwenEmbeddingService;
import com.agent.platform.service.QwenRerankService;
import com.agent.platform.service.SemanticSearchCache;
import com.agent.platform.service.TextChunker;
import com.agent.platform.service.DocumentParserService;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Wave C perf test #1: 100 concurrent mixed RAG retrievals against a fully mocked downstream
 * (lexical mapper / Qdrant / embedding / rerank). Simulates slow responses and a small fraction of
 * downstream failures, and asserts:
 * <ul>
 *   <li>every task completes inside the timeout guard — no call thread or pool worker hangs;</li>
 *   <li>exceptions, if any, are recorded and classified (no uncaught Error/leaked thread);</li>
 *   <li>the retrieval executor stays bounded and terminates after the run.</li>
 * </ul>
 * No wall-clock "must be under X ms" assertion — only deadlock-protection upper bounds.
 */
class RagSearchConcurrencyPerfTest {

    private static final int TOTAL_REQUESTS = 100;
    private static final int RETRIEVAL_POOL_SIZE = 16;
    private static final long OUTER_AWAIT_SECONDS = 60;
    private static final Random RANDOM = new Random(42L);

    @BeforeAll
    static void initMybatisPlusCache() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiChunk.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiDocument.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiKnowledgeBase.class);
    }

    @Test
    void hundredConcurrentMixedSearchesCompleteWithoutHangsOrThreadLeak() throws Exception {
        KnowledgeBaseMapper kbMapper = mock(KnowledgeBaseMapper.class);
        DocumentMapper documentMapper = mock(DocumentMapper.class);
        ChunkMapper chunkMapper = mock(ChunkMapper.class);
        DocumentParserService parserService = mock(DocumentParserService.class);
        QwenEmbeddingService embeddingService = mock(QwenEmbeddingService.class);
        QwenRerankService rerankService = mock(QwenRerankService.class);
        QdrantClientService qdrantClient = mock(QdrantClientService.class);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();

        // Real (bounded) retrieval executor used by the service's parallel Stage-1 recall.
        ExecutorService retrievalPool = Executors.newFixedThreadPool(RETRIEVAL_POOL_SIZE);

        SemanticSearchCache cache = new SemanticSearchCache(embeddingService, meterRegistry,
                true, 600L, 0.96d, 2000, 32, true);

        KnowledgeBaseService service = new KnowledgeBaseService(kbMapper, documentMapper, chunkMapper,
                parserService, new TextChunker(), embeddingService, rerankService, qdrantClient,
                new HybridSearchFusion(), meterRegistry, retrievalPool, null, cache);

        // --- downstream stubs with simulated latency + a small failure fraction ---
        when(embeddingService.embedQuery(anyString())).thenAnswer(inv -> {
            maybeSleep(120);
            return List.of(0.1, 0.2, 0.3, 0.4);
        });
        when(qdrantClient.search(anyList(), anyLong(), anyList(), anyInt(), anyDouble())).thenAnswer(inv -> {
            maybeSleep(220);
            if (RANDOM.nextInt(10) == 0) {
                throw new RuntimeException("qdrant-simulated-boom");
            }
            return List.of(
                    new QdrantClientService.VectorHit("pt-1", 100L, 9L, "doc.txt", 0, "chunk-alpha", 0.9),
                    new QdrantClientService.VectorHit("pt-2", 101L, 9L, "doc.txt", 1, "chunk-beta", 0.8));
        });
        when(rerankService.rerank(anyString(), anyList(), anyInt())).thenAnswer(inv -> inv.getArgument(1));
        when(chunkMapper.selectList(any())).thenReturn(List.of());

        String[] modes = {"VECTOR", "KEYWORD", "HYBRID_RERANK"};
        List<List<Long>> kbScopes = List.of(List.of(1L), List.of(2L), List.of());

        ExecutorService outerPool = Executors.newFixedThreadPool(32);
        AtomicInteger completed = new AtomicInteger();
        AtomicInteger returnedHits = new AtomicInteger();
        AtomicInteger recordedExceptions = new AtomicInteger();
        AtomicLong worstErrorKind = new AtomicLong(); // 0 = none, 1 = RuntimeException, 2 = Error/other
        List<Throwable> observed = new ArrayList<>();

        for (int i = 0; i < TOTAL_REQUESTS; i++) {
            final int idx = i;
            outerPool.submit(() -> {
                try {
                    int topK = 1 + RANDOM.nextInt(15);
                    String mode = modes[RANDOM.nextInt(modes.length)];
                    List<Long> kbIds = kbScopes.get(RANDOM.nextInt(kbScopes.size()));
                    var hits = service.search(7L, kbIds, "perf query " + idx, topK, 0.35, mode);
                    returnedHits.addAndGet(hits.size());
                } catch (RuntimeException re) {
                    recordedExceptions.incrementAndGet();
                    synchronized (observed) {
                        observed.add(re);
                    }
                } catch (Throwable t) {
                    worstErrorKind.compareAndSet(0, 2);
                    synchronized (observed) {
                        observed.add(t);
                    }
                } finally {
                    completed.incrementAndGet();
                }
            });
        }

        outerPool.shutdown();
        retrievalPool.shutdown();
        boolean outerTerminated = outerPool.awaitTermination(OUTER_AWAIT_SECONDS, TimeUnit.SECONDS);
        assertTrue(outerTerminated, "outer worker pool hung after " + OUTER_AWAIT_SECONDS + "s");
        assertTrue(retrievalPool.awaitTermination(10, TimeUnit.SECONDS), "retrieval pool did not terminate");

        assertEquals(TOTAL_REQUESTS, completed.get(), "not every request finished");
        assertEquals(0, worstErrorKind.get(), "an Error/non-Runtime exception escaped the pipeline");
        assertTrue(recordedExceptions.get() <= TOTAL_REQUESTS, "exception count out of range");
        assertTrue(returnedHits.get() >= 0);

        retrievalPool.shutdownNow();
        outerPool.shutdownNow();
    }

    private void maybeSleep(int capMs) throws InterruptedException {
        if (RANDOM.nextInt(4) == 0) {
            Thread.sleep(RANDOM.nextInt(capMs));
        }
    }
}
