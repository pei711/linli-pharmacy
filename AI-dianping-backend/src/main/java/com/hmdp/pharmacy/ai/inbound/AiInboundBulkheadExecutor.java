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
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Bounded bulkhead executor isolating slow OCR/LLM model calls from core booking Tomcat workers
 * and database connection pools, using AbortPolicy fast-fail and a timeout circuit breaker.
 */
@Component
public class AiInboundBulkheadExecutor implements AutoCloseable {
    public enum CircuitState {
        CLOSED,
        OPEN,
        HALF_OPEN
    }

    private final ThreadPoolExecutor pool;
    private final long defaultTimeoutMs;
    private final int circuitFailureThreshold;
    private final long circuitOpenDurationNanos;
    private final LongSupplier nanoTimeSupplier;
    private final Object circuitLock = new Object();

    private CircuitState circuitState = CircuitState.CLOSED;
    private int consecutiveFailures = 0;
    private long openedAtNanos = 0L;
    private boolean halfOpenProbeInFlight = false;

    private final AtomicLong completedCount = new AtomicLong(0);
    private final AtomicLong rejectedCount = new AtomicLong(0);
    private final AtomicLong timeoutCount = new AtomicLong(0);
    private final AtomicLong circuitOpenRejectCount = new AtomicLong(0);

    public AiInboundBulkheadExecutor(int corePoolSize, int maxPoolSize, int queueCapacity, long defaultTimeoutMs) {
        this(corePoolSize, maxPoolSize, queueCapacity, defaultTimeoutMs, 5, 10_000L, System::nanoTime);
    }

    @Autowired
    public AiInboundBulkheadExecutor(
            @Value("${app.pharmacy.ocr.bulkhead.core-size:4}") int corePoolSize,
            @Value("${app.pharmacy.ocr.bulkhead.max-size:4}") int maxPoolSize,
            @Value("${app.pharmacy.ocr.bulkhead.queue-capacity:8}") int queueCapacity,
            @Value("${app.pharmacy.ocr.bulkhead.timeout-ms:5000}") long defaultTimeoutMs,
            @Value("${app.pharmacy.ocr.circuit.failure-threshold:5}") int circuitFailureThreshold,
            @Value("${app.pharmacy.ocr.circuit.open-duration-ms:10000}") long circuitOpenDurationMs) {
        this(corePoolSize, maxPoolSize, queueCapacity, defaultTimeoutMs,
                circuitFailureThreshold, circuitOpenDurationMs, System::nanoTime);
    }

    public AiInboundBulkheadExecutor(
            int corePoolSize,
            int maxPoolSize,
            int queueCapacity,
            long defaultTimeoutMs,
            int circuitFailureThreshold,
            long circuitOpenDurationMs,
            LongSupplier nanoTimeSupplier) {
        if (corePoolSize <= 0 || maxPoolSize < corePoolSize || queueCapacity <= 0
                || defaultTimeoutMs <= 0 || circuitFailureThreshold <= 0 || circuitOpenDurationMs <= 0) {
            throw new IllegalArgumentException("Invalid AI bulkhead configuration");
        }
        this.defaultTimeoutMs = defaultTimeoutMs;
        this.circuitFailureThreshold = circuitFailureThreshold;
        this.circuitOpenDurationNanos = TimeUnit.MILLISECONDS.toNanos(circuitOpenDurationMs);
        this.nanoTimeSupplier = nanoTimeSupplier;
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
        boolean isProbe = acquireCircuitPermit();
        Future<T> future;
        try {
            future = pool.submit(task::get);
        } catch (RejectedExecutionException rejected) {
            releaseHalfOpenOnAbort(isProbe);
            rejectedCount.incrementAndGet();
            throw new OcrServiceUnavailableException(
                    "AI 识别队列已满，已降级为人工录入；核心预约链路未受影响", rejected);
        }
        try {
            T result = future.get(timeoutMs, TimeUnit.MILLISECONDS);
            completedCount.incrementAndGet();
            recordCircuitSuccess();
            return result;
        } catch (TimeoutException timeout) {
            future.cancel(true);
            timeoutCount.incrementAndGet();
            recordCircuitFailure();
            throw new OcrServiceUnavailableException(
                    "AI 识别超时，已降级为人工录入；库存与核心预约未变更", timeout);
        } catch (InterruptedException interrupted) {
            future.cancel(true);
            releaseHalfOpenOnAbort(isProbe);
            Thread.currentThread().interrupt();
            throw new OcrServiceUnavailableException("AI 识别任务被中断，已降级为人工录入", interrupted);
        } catch (ExecutionException execution) {
            Throwable cause = execution.getCause();
            if (cause instanceof OcrServiceUnavailableException) {
                recordCircuitFailure();
            } else {
                releaseHalfOpenOnAbort(isProbe);
            }
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IllegalStateException("AI 识别执行失败", cause);
        }
    }

    /** Non-blocking handoff onto the bounded AI bulkhead so caller threads return immediately. */
    public <T> CompletableFuture<T> submitAsync(Supplier<T> task, long timeoutMs) {
        boolean isProbe;
        try {
            isProbe = acquireCircuitPermit();
        } catch (OcrServiceUnavailableException openEx) {
            CompletableFuture<T> failed = new CompletableFuture<>();
            failed.completeExceptionally(openEx);
            return failed;
        }
        try {
            return CompletableFuture.supplyAsync(task, pool)
                    .orTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                    .whenComplete((ok, err) -> {
                        if (err == null) {
                            completedCount.incrementAndGet();
                            recordCircuitSuccess();
                        } else {
                            Throwable root = err instanceof CompletionException && err.getCause() != null
                                    ? err.getCause() : err;
                            if (root instanceof TimeoutException) {
                                timeoutCount.incrementAndGet();
                                recordCircuitFailure();
                            } else if (root instanceof OcrServiceUnavailableException) {
                                recordCircuitFailure();
                            } else {
                                releaseHalfOpenOnAbort(isProbe);
                            }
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
            releaseHalfOpenOnAbort(isProbe);
            rejectedCount.incrementAndGet();
            CompletableFuture<T> failed = new CompletableFuture<>();
            failed.completeExceptionally(new OcrServiceUnavailableException(
                    "AI 识别队列已满，已快速降级为人工录入", rejected));
            return failed;
        }
    }

    private boolean acquireCircuitPermit() {
        long now = nanoTimeSupplier.getAsLong();
        synchronized (circuitLock) {
            if (circuitState == CircuitState.OPEN) {
                if (now - openedAtNanos < circuitOpenDurationNanos) {
                    circuitOpenRejectCount.incrementAndGet();
                    throw new OcrServiceUnavailableException("AI 识别超时熔断已开启，已快速降级为人工录入", null);
                }
                circuitState = CircuitState.HALF_OPEN;
                halfOpenProbeInFlight = true;
                return true;
            }
            if (circuitState == CircuitState.HALF_OPEN) {
                if (halfOpenProbeInFlight) {
                    circuitOpenRejectCount.incrementAndGet();
                    throw new OcrServiceUnavailableException("AI 识别半开探测中，已快速降级为人工录入", null);
                }
                halfOpenProbeInFlight = true;
                return true;
            }
            return false;
        }
    }

    private void recordCircuitSuccess() {
        synchronized (circuitLock) {
            consecutiveFailures = 0;
            halfOpenProbeInFlight = false;
            circuitState = CircuitState.CLOSED;
        }
    }

    private void recordCircuitFailure() {
        long now = nanoTimeSupplier.getAsLong();
        synchronized (circuitLock) {
            halfOpenProbeInFlight = false;
            consecutiveFailures++;
            if (circuitState == CircuitState.HALF_OPEN || consecutiveFailures >= circuitFailureThreshold) {
                circuitState = CircuitState.OPEN;
                openedAtNanos = now;
            }
        }
    }

    private void releaseHalfOpenOnAbort(boolean isProbe) {
        if (!isProbe) {
            return;
        }
        synchronized (circuitLock) {
            if (circuitState == CircuitState.HALF_OPEN) {
                halfOpenProbeInFlight = false;
            }
        }
    }

    public CircuitState getCircuitState() {
        synchronized (circuitLock) {
            return circuitState;
        }
    }

    public long getCircuitOpenRejectCount() {
        return circuitOpenRejectCount.get();
    }

    public void resetCircuitBreaker() {
        synchronized (circuitLock) {
            circuitState = CircuitState.CLOSED;
            consecutiveFailures = 0;
            openedAtNanos = 0L;
            halfOpenProbeInFlight = false;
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
