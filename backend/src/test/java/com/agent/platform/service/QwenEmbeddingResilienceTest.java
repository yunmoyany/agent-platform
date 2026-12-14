package com.agent.platform.service;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.web.client.ResourceAccessException;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class QwenEmbeddingResilienceTest {

    @SuppressWarnings("unchecked")
    @Test
    void singleFlightCoalesces50ConcurrentColdQueriesIntoSingleUpstreamCall() throws Exception {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valOps = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valOps);
        when(valOps.get(anyString())).thenReturn(null);

        SimpleMeterRegistry metrics = new SimpleMeterRegistry();
        AtomicInteger upstreamCalls = new AtomicInteger(0);

        QwenEmbeddingService service = new QwenEmbeddingService(redis, new ObjectMapper(), null, metrics) {
            @Override
            protected List<List<Double>> callRemoteEmbeddingApi(List<String> sub) {
                upstreamCalls.incrementAndGet();
                try {
                    Thread.sleep(60); // simulate DashScope network RTT
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return List.of(List.of(0.11, 0.22, 0.33, 0.44));
            }
        };

        int concurrency = 50;
        CountDownLatch ready = new CountDownLatch(concurrency);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(concurrency);

        try {
            List<Future<List<Double>>> futures = new ArrayList<>();
            for (int i = 0; i < concurrency; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    return service.embedQuery("ConcurrentHashMap 1.8 CAS synchronized");
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();

            for (Future<List<Double>> f : futures) {
                assertEquals(List.of(0.11, 0.22, 0.33, 0.44), f.get(5, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }

        // Stampede protection: 50 concurrent cold queries resulted in EXACTLY 1 upstream call (98% reduction)
        assertEquals(1, upstreamCalls.get(), "Expected Single-Flight coalescing to trigger exactly 1 upstream API call");

        // Subsequent query must hit L1 Caffeine directly without touching Redis or upstream
        reset(valOps);
        assertEquals(List.of(0.11, 0.22, 0.33, 0.44), service.embedQuery("ConcurrentHashMap 1.8 CAS synchronized"));
        assertEquals(1, upstreamCalls.get());
        verifyNoInteractions(valOps);
        assertTrue(metrics.counter("agent.embedding.cache.requests", "tier", "l1").count() >= 1.0);
    }

    @Test
    void retriesTransientNetworkErrorsWithBackoffAndRecovers() {
        Retry fastRetry = Retry.of("testEmbRetry", RetryConfig.custom()
                .maxAttempts(3)
                .waitDuration(Duration.ofMillis(10))
                .retryOnException(ex -> !(ex instanceof BusinessException))
                .build());

        AtomicInteger attempts = new AtomicInteger(0);
        QwenEmbeddingService service = new QwenEmbeddingService(null, new ObjectMapper(), fastRetry, null) {
            @Override
            protected List<List<Double>> callRemoteEmbeddingApi(List<String> sub) {
                if (attempts.incrementAndGet() < 3) {
                    throw new ResourceAccessException("transient timeout");
                }
                return List.of(List.of(1.0, 2.0));
            }
        };

        List<List<Double>> out = service.embedBatch(List.of("hello"));
        assertEquals(3, attempts.get());
        assertEquals(List.of(1.0, 2.0), out.get(0));
    }

    @Test
    void doesNotRetryDeterministicBusinessException() {
        Retry fastRetry = Retry.of("testNoRetry4xx", RetryConfig.custom()
                .maxAttempts(3)
                .waitDuration(Duration.ofMillis(10))
                .retryOnException(ex -> !(ex instanceof BusinessException))
                .build());

        AtomicInteger attempts = new AtomicInteger(0);
        QwenEmbeddingService service = new QwenEmbeddingService(null, new ObjectMapper(), fastRetry, null) {
            @Override
            protected List<List<Double>> callRemoteEmbeddingApi(List<String> sub) {
                attempts.incrementAndGet();
                throw new BusinessException(ErrorCode.EMBEDDING_ERROR, "missing api key");
            }
        };

        assertThrows(BusinessException.class, () -> service.embedBatch(List.of("hello")));
        assertEquals(1, attempts.get(), "Deterministic BusinessException must NOT be retried");
    }
}
