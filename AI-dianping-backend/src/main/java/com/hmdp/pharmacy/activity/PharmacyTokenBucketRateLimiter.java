package com.hmdp.pharmacy.activity;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * In-memory per-activity token bucket rate limiter guarding the reservation ingress
 * and providing a tighter throttle during Redis-outage DB fallback.
 */
@Component
public class PharmacyTokenBucketRateLimiter {
    private static final double NANOS_PER_SECOND = 1_000_000_000.0;

    private final double capacity;
    private final double refillPerSecond;
    private final double fallbackCapacity;
    private final double fallbackRefillPerSecond;
    private final LongSupplier nanoTimeSupplier;
    private final ConcurrentHashMap<Long, Bucket> primaryBuckets = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Bucket> fallbackBuckets = new ConcurrentHashMap<>();
    private final AtomicLong rejectedCount = new AtomicLong(0);
    private final AtomicLong fallbackRejectedCount = new AtomicLong(0);

    @Autowired
    public PharmacyTokenBucketRateLimiter(
            @Value("${app.pharmacy.seckill.token-bucket.capacity:2000}") double capacity,
            @Value("${app.pharmacy.seckill.token-bucket.refill-per-second:1500}") double refillPerSecond,
            @Value("${app.pharmacy.seckill.token-bucket.fallback-capacity:200}") double fallbackCapacity,
            @Value("${app.pharmacy.seckill.token-bucket.fallback-refill-per-second:150}") double fallbackRefillPerSecond) {
        this(capacity, refillPerSecond, fallbackCapacity, fallbackRefillPerSecond, System::nanoTime);
    }

    public PharmacyTokenBucketRateLimiter(
            double capacity,
            double refillPerSecond,
            double fallbackCapacity,
            double fallbackRefillPerSecond,
            LongSupplier nanoTimeSupplier) {
        if (capacity <= 0 || refillPerSecond <= 0 || fallbackCapacity <= 0 || fallbackRefillPerSecond <= 0) {
            throw new IllegalArgumentException("Token bucket capacity and refill rate must be positive");
        }
        this.capacity = capacity;
        this.refillPerSecond = refillPerSecond;
        this.fallbackCapacity = fallbackCapacity;
        this.fallbackRefillPerSecond = fallbackRefillPerSecond;
        this.nanoTimeSupplier = nanoTimeSupplier;
    }

    public boolean tryAcquire(long activityId) {
        Bucket bucket = primaryBuckets.computeIfAbsent(
                activityId,
                ignored -> new Bucket(capacity, refillPerSecond, nanoTimeSupplier.getAsLong()));
        if (bucket.tryConsume(nanoTimeSupplier.getAsLong())) {
            return true;
        }
        rejectedCount.incrementAndGet();
        return false;
    }

    public boolean tryAcquireFallback(long activityId) {
        Bucket bucket = fallbackBuckets.computeIfAbsent(
                activityId,
                ignored -> new Bucket(fallbackCapacity, fallbackRefillPerSecond, nanoTimeSupplier.getAsLong()));
        if (bucket.tryConsume(nanoTimeSupplier.getAsLong())) {
            return true;
        }
        fallbackRejectedCount.incrementAndGet();
        return false;
    }

    public long getRejectedCount() {
        return rejectedCount.get();
    }

    public long getFallbackRejectedCount() {
        return fallbackRejectedCount.get();
    }

    private static final class Bucket {
        private final double capacity;
        private final double refillPerSecond;
        private double tokens;
        private long lastRefillNanos;

        private Bucket(double capacity, double refillPerSecond, long nowNanos) {
            this.capacity = capacity;
            this.refillPerSecond = refillPerSecond;
            this.tokens = capacity;
            this.lastRefillNanos = nowNanos;
        }

        private synchronized boolean tryConsume(long nowNanos) {
            if (nowNanos > lastRefillNanos) {
                double elapsedSeconds = (nowNanos - lastRefillNanos) / NANOS_PER_SECOND;
                tokens = Math.min(capacity, tokens + elapsedSeconds * refillPerSecond);
                lastRefillNanos = nowNanos;
            }
            if (tokens >= 1.0) {
                tokens -= 1.0;
                return true;
            }
            return false;
        }
    }
}
