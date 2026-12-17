package com.hmdp.pharmacy.activity;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

@Service
@ConditionalOnProperty(name = "app.pharmacy.seckill.enabled", havingValue = "true")
public class ActivityRedisService {
    /**
     * Default 1 (single stock key). The 2026-12-17 benchmark
     * (docs/PERFORMANCE_BENCHMARK.md) compared 1/4/8/16 buckets: on a single
     * Redis instance the Lua script is serialized anyway and every request
     * also touches the total-stock mirror key, so bucketing bought no
     * full-link throughput, cost extra Lua time in tail contention, and
     * introduced fragmentation under-selling for multi-quantity purchases.
     * The bucketing mechanism stays configurable
     * (app.pharmacy.seckill.stock-buckets) for a future Redis Cluster
     * layout where buckets can land on different slots/nodes.
     */
    public static final int DEFAULT_STOCK_BUCKETS = 1;
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");
    private static final DefaultRedisScript<Long> INIT_SCRIPT = new DefaultRedisScript<>();
    private static final DefaultRedisScript<Long> COMPLETE_SCRIPT = new DefaultRedisScript<>();
    private static final DefaultRedisScript<Long> CANCEL_SCRIPT = new DefaultRedisScript<>();

    static {
        INIT_SCRIPT.setLocation(new ClassPathResource("pharmacy/activity-init.lua"));
        INIT_SCRIPT.setResultType(Long.class);
        COMPLETE_SCRIPT.setLocation(new ClassPathResource("pharmacy/complete-reservation.lua"));
        COMPLETE_SCRIPT.setResultType(Long.class);
        CANCEL_SCRIPT.setLocation(new ClassPathResource("pharmacy/cancel-order-redis.lua"));
        CANCEL_SCRIPT.setResultType(Long.class);
    }

    private final StringRedisTemplate redis;
    private final int stockBuckets;

    public ActivityRedisService(StringRedisTemplate redis) {
        this(redis, DEFAULT_STOCK_BUCKETS);
    }

    @Autowired
    public ActivityRedisService(
            StringRedisTemplate redis,
            @Value("${app.pharmacy.seckill.stock-buckets:" + DEFAULT_STOCK_BUCKETS + "}") int stockBuckets) {
        this.redis = redis;
        this.stockBuckets = Math.max(1, stockBuckets);
    }

    public static String stockBucketKey(long activityId, int bucketIndex) {
        return "pharmacy:seckill:stock:" + activityId + ":b:" + bucketIndex;
    }

    public static List<String> stockBucketKeys(long activityId, int bucketCount) {
        int count = Math.max(1, bucketCount);
        List<String> keys = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            keys.add(stockBucketKey(activityId, i));
        }
        return keys;
    }

    public int getStockBuckets() {
        return stockBuckets;
    }

    public Long initialize(ActivityInventoryService.Publication activity, long ttlSeconds) {
        String id = Long.toString(activity.id());
        long startsAt = activity.startAt().atZone(BUSINESS_ZONE).toEpochSecond();
        long endsAt = activity.endAt().atZone(BUSINESS_ZONE).toEpochSecond();
        List<String> keys = new ArrayList<>(3 + stockBuckets);
        keys.add("pharmacy:seckill:stock:" + id);
        keys.add("pharmacy:seckill:status:" + id);
        keys.add("pharmacy:seckill:activity:" + id);
        if (stockBuckets > 1) {
            keys.addAll(stockBucketKeys(activity.id(), stockBuckets));
        }
        return redis.execute(INIT_SCRIPT,
                keys,
                Integer.toString(activity.quantity()), Long.toString(startsAt), Long.toString(endsAt),
                Long.toString(activity.medicineId()), Integer.toString(activity.mayInitializeRedis() ? 1 : 0),
                Long.toString(ttlSeconds), Integer.toString(activity.perUserLimit()));
    }

    public Long completeReservation(String requestId, long activityId, String orderNo) {
        return redis.execute(COMPLETE_SCRIPT,
                List.of("pharmacy:seckill:reservation:" + requestId, "pharmacy:seckill:pending:" + activityId),
                requestId, orderNo);
    }

    public Long cancelReservation(String requestId, long activityId, String orderNo,
                                  int restoreStock, long userId) {
        List<String> keys = new ArrayList<>(4 + stockBuckets);
        keys.add("pharmacy:seckill:stock:" + activityId);
        keys.add("pharmacy:seckill:user:" + activityId);
        keys.add("pharmacy:seckill:reservation:" + requestId);
        keys.add("pharmacy:seckill:pending:" + activityId);
        if (stockBuckets > 1) {
            keys.addAll(stockBucketKeys(activityId, stockBuckets));
        }
        return redis.execute(CANCEL_SCRIPT,
                keys,
                requestId, orderNo, Integer.toString(restoreStock), Long.toString(userId));
    }

    /** Reads total available Redis stock across all sharded buckets (or the single key when unsharded). */
    public Integer readTotalBucketStock(long activityId) {
        if (stockBuckets <= 1) {
            String raw = redis.opsForValue().get("pharmacy:seckill:stock:" + activityId);
            return raw == null ? null : Integer.parseInt(raw);
        }
        int total = 0;
        boolean anyPresent = false;
        for (String bucketKey : stockBucketKeys(activityId, stockBuckets)) {
            String raw = redis.opsForValue().get(bucketKey);
            if (raw != null) {
                anyPresent = true;
                total += Integer.parseInt(raw);
            }
        }
        if (anyPresent) {
            return total;
        }
        String mirror = redis.opsForValue().get("pharmacy:seckill:stock:" + activityId);
        return mirror == null ? null : Integer.parseInt(mirror);
    }

    /** Redistributes expected stock across sharded buckets and aligns the summary stock key. */
    public void syncBucketStock(long activityId, int expectedTotalStock) {
        int safeTotal = Math.max(0, expectedTotalStock);
        String mirrorKey = "pharmacy:seckill:stock:" + activityId;
        Long ttlSeconds = redis.getExpire(mirrorKey);
        Duration ttl = ttlSeconds != null && ttlSeconds > 0 ? Duration.ofSeconds(ttlSeconds) : Duration.ofDays(7);
        if (stockBuckets > 1) {
            int base = safeTotal / stockBuckets;
            int rem = safeTotal % stockBuckets;
            for (int i = 0; i < stockBuckets; i++) {
                int share = base + (i < rem ? 1 : 0);
                redis.opsForValue().set(stockBucketKey(activityId, i), Integer.toString(share), ttl);
            }
        }
        redis.opsForValue().set(mirrorKey, Integer.toString(safeTotal), ttl);
    }
}
