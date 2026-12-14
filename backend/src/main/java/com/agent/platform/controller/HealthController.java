package com.agent.platform.controller;

import com.agent.platform.common.Result;
import com.agent.platform.service.QdrantClientService;
import com.agent.platform.service.QwenEmbeddingService;
import com.agent.platform.service.QwenRerankService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

@RestController
@RequestMapping("/api")
public class HealthController {

    private final JdbcTemplate jdbcTemplate;
    private final StringRedisTemplate redisTemplate;
    private final QdrantClientService qdrantClient;
    private final QwenEmbeddingService embeddingService;
    private final QwenRerankService rerankService;

    @Value("${app.version:2.8.0}")
    private String appVersion;

    public HealthController(JdbcTemplate jdbcTemplate,
                            StringRedisTemplate redisTemplate,
                            QdrantClientService qdrantClient,
                            QwenEmbeddingService embeddingService,
                            QwenRerankService rerankService) {
        this.jdbcTemplate = jdbcTemplate;
        this.redisTemplate = redisTemplate;
        this.qdrantClient = qdrantClient;
        this.embeddingService = embeddingService;
        this.rerankService = rerankService;
    }

    @GetMapping("/health")
    public Result<Map<String, Object>> health() {
        boolean mysqlOk = checkMysql();
        boolean redisOk = checkRedis();
        boolean qdrantOk = qdrantClient.isHealthy();

        Map<String, Object> components = new LinkedHashMap<>();
        components.put("mysql", mysqlOk ? "UP" : "DOWN");
        components.put("redis", redisOk ? "UP" : "DOWN");
        components.put("qdrant", qdrantOk ? "UP" : "DOWN");
        components.put("embedding", Map.of(
                "model", embeddingService.getModel(),
                "dimensions", embeddingService.getDimensions(),
                "configured", embeddingService.isConfigured(),
                "cache", embeddingService.cacheStats()
        ));
        components.put("rerank", Map.of(
                "model", rerankService.getModel(),
                "enabled", rerankService.isAvailable(),
                "circuitState", rerankService.getCircuitState()
        ));

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("status", (mysqlOk && qdrantOk) ? "UP" : "DEGRADED");
        data.put("app", "agent-platform");
        data.put("version", appVersion);
        data.put("components", components);
        data.put("time", System.currentTimeMillis());
        return Result.ok(data);
    }

    private boolean checkMysql() {
        try {
            Integer v = jdbcTemplate.queryForObject("SELECT 1", Integer.class);
            return Integer.valueOf(1).equals(v);
        } catch (Exception e) {
            return false;
        }
    }

    private boolean checkRedis() {
        try {
            var conn = redisTemplate.getConnectionFactory();
            if (conn == null) return false;
            return "PONG".equalsIgnoreCase(conn.getConnection().ping());
        } catch (Exception e) {
            return false;
        }
    }
}
