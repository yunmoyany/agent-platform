package com.agent.platform.embedding;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.ai.embedding.EmbeddingResponseMetadata;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 本地 embedding 客户端(阶段 4)
 *
 * 实现 Spring AI 的 EmbeddingModel 接口,把向量计算委托给本地的
 * Python 微服务(fastembed + bge-small-zh-v1.5)。
 *
 * 实现接口的好处:Spring AI 的 SimpleVectorStore 只要一个 EmbeddingModel
 * 就能干活(入库/检索全自动),我们只是把"向量从哪来"换成了 HTTP 调用。
 */
@Slf4j
@Component
public class HttpEmbeddingModel implements EmbeddingModel {

    /** HTTP 客户端(同一实例复用连接;embedding 调用超时在构造器里配置) */
    private final RestClient restClient;
    /** 本地 embedding 微服务的地址,如 http://localhost:8601/embed */
    private final String url;
    /** 模型标识:本地微服务实际加载的是 bge-small-zh-v1.5(仅作日志/说明用途) */
    private static final String MODEL = "bge-small-zh-v1.5";

    /** 注入微服务地址并构建 RestClient(连接 5s / 读取 120s 超时) */
    public HttpEmbeddingModel(@Value("${kb.embedding-service-url:http://localhost:8601/embed}") String url) {
        this.url = url;
        // embedding 要调 120 秒超时:模型首次加载/大文本批量都慢
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(5_000);
        factory.setReadTimeout(120_000);
        this.restClient = RestClient.builder().requestFactory(factory).build();
    }

    /** Spring AI 的核心入口:一批文本 → 一批向量 */
    @Override
    public EmbeddingResponse call(EmbeddingRequest request) {
        List<String> texts = request.getInstructions();
        long start = System.currentTimeMillis();

        JsonNode resp = restClient.post()
                .uri(url)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("texts", texts))
                .retrieve()
                .body(JsonNode.class);

        if (resp == null || !resp.has("vectors")) {
            throw new IllegalStateException("embedding 服务响应异常: " + resp);
        }

        List<Embedding> embeddings = new ArrayList<>();
        int dim = 0;
        for (JsonNode v : resp.path("vectors")) {
            float[] arr = new float[v.size()];
            for (int j = 0; j < v.size(); j++) {
                arr[j] = (float) v.get(j).asDouble();
            }
            // 记录维度,便于日志核对与 bge-small-zh-v1.5 的 512 维是否一致
            dim = arr.length;
            embeddings.add(new Embedding(arr, embeddings.size()));
        }
        log.info("embedding 完成: {} 条文本, {} 维, 耗时 {}ms", texts.size(), dim, System.currentTimeMillis() - start);
        return new EmbeddingResponse(embeddings, new EmbeddingResponseMetadata());
    }

    /** 接口要求实现:单篇文档向量化,直接取文本内容 */
    @Override
    public float[] embed(Document document) {
        return embed(getEmbeddingContent(document));
    }

    /** 维度固定 512(bge-small-zh-v1.5 实测 512 维),避免默认实现每次多算一条测试文本 */
    @Override
    public int dimensions() {
        return 512;
    }
}
