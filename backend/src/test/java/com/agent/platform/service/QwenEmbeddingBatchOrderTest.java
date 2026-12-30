package com.agent.platform.service;

import com.agent.platform.common.BusinessException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Embedding 大批量分批：固定小批次串行请求，返回向量严格按输入顺序回填；
 * 上游少返 / 缺向量时生产解析路径显式抛业务异常，禁止上层按错下标错位写库。
 */
class QwenEmbeddingBatchOrderTest {

    @Test
    void splitsLargeBatchIntoSmallChunksAndPreservesInputOrder() {
        List<Integer> batchSizes = new ArrayList<>();
        AtomicInteger globalIndex = new AtomicInteger();

        QwenEmbeddingService service = new QwenEmbeddingService(null, new ObjectMapper(), null, null) {
            @Override
            protected List<List<Double>> callRemoteEmbeddingApi(List<String> sub) {
                batchSizes.add(sub.size());
                List<List<Double>> out = new ArrayList<>(sub.size());
                for (int i = 0; i < sub.size(); i++) {
                    out.add(List.of((double) globalIndex.getAndIncrement()));
                }
                return out;
            }
        };

        List<String> texts = IntStream.range(0, 25).mapToObj(i -> "chunk-" + i).toList();
        List<List<Double>> vectors = service.embedBatch(texts);

        assertEquals(25, vectors.size(), "返回向量数量必须与输入文本数量一致");
        assertEquals(List.of(10, 10, 5), batchSizes, "应按 batchSize=10 串行分片");
        for (int i = 0; i < 25; i++) {
            assertEquals((double) i, vectors.get(i).get(0), "向量必须按原输入下标回填，禁止按完成顺序拼接");
        }
    }

    @Test
    void throwsWhenUpstreamReturnsFewerVectorsThanTexts() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        // 响应仅 1 条向量，而本批请求 3 条文本
        JsonNode resp = mapper.readTree(
                "{\"data\":[{\"index\":0,\"embedding\":[0.1,0.2]}]}");

        QwenEmbeddingService service = newServiceWithStubbedRemote(mapper, resp);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.embedBatch(List.of("a", "b", "c")));
        assertTrue(ex.getMessage().contains("不匹配") || ex.getMessage().contains("向量"));
    }

    @Test
    void throwsWhenUpstreamOmitsVectorForOneIndex() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        // 三条向量齐全，但 index 1 缺 embedding 字段
        JsonNode resp = mapper.readTree(
                "{\"data\":[{\"index\":0,\"embedding\":[0.1]},{\"index\":1},{\"index\":2,\"embedding\":[0.3]}]}");

        QwenEmbeddingService service = newServiceWithStubbedRemote(mapper, resp);

        assertThrows(BusinessException.class,
                () -> service.embedBatch(List.of("a", "b", "c")));
    }

    @Test
    void emptyInputReturnsEmptyWithoutCallingUpstream() {
        AtomicInteger calls = new AtomicInteger();
        QwenEmbeddingService service = new QwenEmbeddingService(null, new ObjectMapper(), null, null) {
            @Override
            protected List<List<Double>> callRemoteEmbeddingApi(List<String> sub) {
                calls.incrementAndGet();
                return List.of();
            }
        };

        assertTrue(service.embedBatch(List.of()).isEmpty());
        assertTrue(service.embedBatch(null).isEmpty());
        assertEquals(0, calls.get(), "空输入不得触达上游");
    }

    /** 构造走真实生产解析路径的服务：注入非空 apiKey 与 deep-stub RestClient。 */
    private QwenEmbeddingService newServiceWithStubbedRemote(ObjectMapper mapper, JsonNode resp) throws Exception {
        RestClient stub = mock(RestClient.class, RETURNS_DEEP_STUBS);
        when(stub.post()
                .uri(anyString())
                .contentType(any())
                .header(anyString(), anyString())
                .body(any())
                .retrieve()
                .body(JsonNode.class))
                .thenReturn(resp);

        QwenEmbeddingService service = new QwenEmbeddingService(null, mapper, null, null);
        setField(service, "restClient", stub);
        setField(service, "apiKey", "sk-test-key-not-real");
        return service;
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field f = QwenEmbeddingService.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }
}
