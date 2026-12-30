package com.agent.platform.config;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Lifecycle / boundedness / rejection-policy tests for the platform's custom RAG executors
 * defined in {@link AsyncConfig}. No Spring context, DB or Redis is involved.
 */
class AsyncPoolLifecycleTest {

    private final List<ThreadPoolTaskExecutor> executors = new ArrayList<>();

    private ThreadPoolTaskExecutor track(ThreadPoolTaskExecutor executor) {
        executors.add(executor);
        return executor;
    }

    @AfterEach
    void tearDown() {
        executors.forEach(ThreadPoolTaskExecutor::shutdown);
    }

    @Test
    void ragPoolsAreBoundedAndUseCallerRunsPolicy() throws Exception {
        ThreadPoolTaskExecutor ingestion = track((ThreadPoolTaskExecutor) new AsyncConfig().ragIngestionExecutor());
        ThreadPoolTaskExecutor retrieval = track((ThreadPoolTaskExecutor) new AsyncConfig().ragRetrievalExecutor());
        ingestion.initialize();
        retrieval.initialize();

        assertEquals(2, ingestion.getCorePoolSize());
        assertEquals(6, ingestion.getMaxPoolSize());
        assertEquals(100, configuredQueueCapacity(ingestion));
        assertInstanceOf(LinkedBlockingQueue.class, ingestion.getThreadPoolExecutor().getQueue());
        assertInstanceOf(ThreadPoolExecutor.CallerRunsPolicy.class,
                ingestion.getThreadPoolExecutor().getRejectedExecutionHandler());

        assertEquals(4, retrieval.getCorePoolSize());
        assertEquals(12, retrieval.getMaxPoolSize());
        assertEquals(200, configuredQueueCapacity(retrieval));
        assertInstanceOf(LinkedBlockingQueue.class, retrieval.getThreadPoolExecutor().getQueue());
        assertInstanceOf(ThreadPoolExecutor.CallerRunsPolicy.class,
                retrieval.getThreadPoolExecutor().getRejectedExecutionHandler());

        // Graceful shutdown must wait for in-flight tasks (container-managed DisposableBean).
        assertTrue(waitForTasksToCompleteOnShutdown(ingestion));
        assertTrue(waitForTasksToCompleteOnShutdown(retrieval));
    }

    @Test
    void callerRunsPolicyDoesNotDropTasksUnderSaturation() throws Exception {
        // Replicate the configured CallerRuns policy on a tight one-thread pool. The single thread
        // is occupied; the second task is rejected and CallerRuns runs it on the caller thread,
        // proving the policy never silently drops a task.
        ThreadPoolTaskExecutor pool = new ThreadPoolTaskExecutor();
        pool.setCorePoolSize(1);
        pool.setMaxPoolSize(1);
        pool.setQueueCapacity(0); // SynchronousQueue: hand off directly, no backlog queue
        pool.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        pool.setThreadNamePrefix("test-rag-");
        pool.initialize();
        track(pool);

        CountDownLatch occupied = new CountDownLatch(1);
        CountDownLatch released = new CountDownLatch(1);
        AtomicInteger done = new AtomicInteger();

        pool.execute(() -> {
            try {
                occupied.countDown();
                released.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        });
        occupied.await(5, TimeUnit.SECONDS);

        // Thread busy; this hand-off cannot queue, so the rejected task runs on the caller thread.
        pool.execute(done::incrementAndGet);

        released.countDown();
        pool.shutdown();
        assertTrue(pool.getThreadPoolExecutor().awaitTermination(5, TimeUnit.SECONDS));
        assertEquals(1, done.get(), "CallerRunsPolicy must run the rejected task on the caller, none dropped");
    }

    @Test
    void shutdownStopsAcceptingTasksAndPoolThreadsExit() throws Exception {
        ThreadPoolTaskExecutor pool = track((ThreadPoolTaskExecutor) new AsyncConfig().ragIngestionExecutor());
        pool.initialize();
        pool.execute(() -> {
        });

        pool.shutdown();
        assertTrue(pool.getThreadPoolExecutor().isShutdown(), "executor must accept no new tasks after shutdown");
        assertTrue(pool.getThreadPoolExecutor().awaitTermination(5, TimeUnit.SECONDS));
        assertTrue(pool.getThreadPoolExecutor().isTerminated(), "pool threads must exit after shutdown");
    }

    private static int configuredQueueCapacity(ThreadPoolTaskExecutor executor) throws Exception {
        Field field = ThreadPoolTaskExecutor.class.getDeclaredField("queueCapacity");
        field.setAccessible(true);
        return field.getInt(executor);
    }

    private static boolean waitForTasksToCompleteOnShutdown(ThreadPoolTaskExecutor executor) throws Exception {
        Field field = Class.forName("org.springframework.scheduling.concurrent.ExecutorConfigurationSupport")
                .getDeclaredField("waitForTasksToCompleteOnShutdown");
        field.setAccessible(true);
        return field.getBoolean(executor);
    }
}
