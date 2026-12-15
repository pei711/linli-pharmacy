package com.hmdp.pharmacy.ai.inbound;

import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Bounded bulkhead executor isolating slow OCR/LLM model calls from core booking Tomcat workers
 * and database connection pools, using AbortPolicy fast-fail rather than CallerRunsPolicy.
 */
@Component
public class AiInboundBulkheadExecutor implements AutoCloseable {
    private final ThreadPoolExecutor pool;
    private final long defaultTimeoutMs;
    private final AtomicLong completedCount = new AtomicLong(0);
    private final AtomicLong rejectedCount = new AtomicLong(0);
    private final AtomicLong timeoutCount = new AtomicLong(0);

    @Autowired
    public AiInboundBulkheadExecutor(
            @Value("${app.pharmacy.ocr.bulkhead.core-size:4}") int corePoolSize,
            @Value("${app.pharmacy.ocr.bulkhead.max-size:4}") int maxPoolSize,
            @Value("${app.pharmacy.ocr.bulkhead.queue-capacity:8}") int queueCapacity,
            @Value("${app.pharmacy.ocr.bulkhead.timeout-ms:5000}") long defaultTimeoutMs) {
        if (corePoolSize <= 0 || maxPoolSize < corePoolSize || queueCapacity <= 0 || defaultTimeoutMs <= 0) {
            throw new IllegalArgumentException("Invalid AI bulkhead configuration");
        }
        this.defaultTimeoutMs = defaultTimeoutMs;
        AtomicInteger seq = new AtomicInteger(1);
        ThreadFactory factory = runnable -> {
            Thread thread = new Thread(runnable, "ai-inbound-bulkhead-" + seq.getAndIncrement());
            thread.setDaemon(true);
            return thread;
        };
        this.pool = new ThreadPoolExecutor(
                corePoolSize,
                maxPoolSize,
                30L,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(queueCapacity),
                factory,
                new ThreadPoolExecutor.AbortPolicy());
    }

    public <T> T executeWithIsolation(Supplier<T> task) {
        return executeWithIsolation(task, defaultTimeoutMs);
    }

    public <T> T executeWithIsolation(Supplier<T> task, long timeoutMs) {
        Future<T> future;
        try {
            future = pool.submit(task::get);
        } catch (RejectedExecutionException rejected) {
            rejectedCount.incrementAndGet();
            throw new OcrServiceUnavailableException(
                    "AI 识别队列已满，已降级为人工录入；核心预约链路未受影响", rejected);
        }
        try {
            T result = future.get(timeoutMs, TimeUnit.MILLISECONDS);
            completedCount.incrementAndGet();
            return result;
        } catch (TimeoutException timeout) {
            future.cancel(true);
            timeoutCount.incrementAndGet();
            throw new OcrServiceUnavailableException(
                    "AI 识别超时，已降级为人工录入；库存与核心预约未变更", timeout);
        } catch (InterruptedException interrupted) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new OcrServiceUnavailableException("AI 识别任务被中断，已降级为人工录入", interrupted);
        } catch (ExecutionException execution) {
            Throwable cause = execution.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IllegalStateException("AI 识别执行失败", cause);
        }
    }

    /** Non-blocking handoff onto the bounded AI bulkhead so caller threads return immediately. */
    public <T> CompletableFuture<T> submitAsync(Supplier<T> task, long timeoutMs) {
        try {
            return CompletableFuture.supplyAsync(task, pool)
                    .orTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                    .whenComplete((ok, err) -> {
                        if (err == null) {
                            completedCount.incrementAndGet();
                        } else if (err instanceof TimeoutException || err.getCause() instanceof TimeoutException) {
                            timeoutCount.incrementAndGet();
                        }
                    })
                    .exceptionally(err -> {
                        Throwable cause = err instanceof CompletionException && err.getCause() != null
                                ? err.getCause() : err;
                        if (cause instanceof RuntimeException runtime) {
                            throw runtime;
                        }
                        throw new OcrServiceUnavailableException("AI 识别超时或异常，已降级为人工录入", cause);
                    });
        } catch (RejectedExecutionException rejected) {
            rejectedCount.incrementAndGet();
            CompletableFuture<T> failed = new CompletableFuture<>();
            failed.completeExceptionally(new OcrServiceUnavailableException(
                    "AI 识别队列已满，已快速降级为人工录入", rejected));
            return failed;
        }
    }

    public long getCompletedCount() { return completedCount.get(); }
    public long getRejectedCount() { return rejectedCount.get(); }
    public long getTimeoutCount() { return timeoutCount.get(); }
    public int getActiveCount() { return pool.getActiveCount(); }

    @PreDestroy
    @Override
    public void close() {
        pool.shutdownNow();
    }
}
