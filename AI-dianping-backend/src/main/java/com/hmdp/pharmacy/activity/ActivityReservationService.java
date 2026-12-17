package com.hmdp.pharmacy.activity;

import com.hmdp.dto.UserDTO;
import com.hmdp.pharmacy.order.PharmacyOrderService;
import com.hmdp.utils.UserHolder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

@Slf4j
@Service
@ConditionalOnProperty(name = "app.pharmacy.seckill.enabled", havingValue = "true")
public class ActivityReservationService {
    private static final DefaultRedisScript<Long> RESERVE_SCRIPT = new DefaultRedisScript<>();
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");

    static {
        RESERVE_SCRIPT.setLocation(new ClassPathResource("pharmacy/reserve.lua"));
        RESERVE_SCRIPT.setResultType(Long.class);
    }

    private final PharmacyRequestService requests;
    private final StringRedisTemplate redis;
    private final int requestTtlSeconds;
    private final int testPauseAfterRedisMs;
    private final int activityRateLimit;
    private final int ipRateLimit;
    private final int userRateLimit;
    private final int stockBuckets;
    private final PharmacyTokenBucketRateLimiter tokenBucket;
    private final PharmacyOrderService orderService;

    public ActivityReservationService(PharmacyRequestService requests,
                                      StringRedisTemplate redis,
                                      int requestTtlSeconds,
                                      int testPauseAfterRedisMs,
                                      int activityRateLimit,
                                      int ipRateLimit,
                                      int userRateLimit) {
        this(requests, redis, requestTtlSeconds, testPauseAfterRedisMs, activityRateLimit,
                ipRateLimit, userRateLimit, ActivityRedisService.DEFAULT_STOCK_BUCKETS,
                new PharmacyTokenBucketRateLimiter(2000, 1500, 200, 150), null);
    }

    @Autowired
    public ActivityReservationService(PharmacyRequestService requests,
                                      StringRedisTemplate redis,
                                      @Value("${app.pharmacy.seckill.request-ttl-seconds:120}") int requestTtlSeconds,
                                      @Value("${app.pharmacy.seckill.test-pause-after-redis-ms:0}") int testPauseAfterRedisMs,
                                      @Value("${app.pharmacy.seckill.activity-rate-per-second:500}") int activityRateLimit,
                                      @Value("${app.pharmacy.seckill.ip-rate-per-second:10}") int ipRateLimit,
                                      @Value("${app.pharmacy.seckill.user-rate-per-second:5}") int userRateLimit,
                                      @Value("${app.pharmacy.seckill.stock-buckets:" + ActivityRedisService.DEFAULT_STOCK_BUCKETS + "}") int stockBuckets,
                                      PharmacyTokenBucketRateLimiter tokenBucket,
                                      PharmacyOrderService orderService) {
        this.requests = requests;
        this.redis = redis;
        this.requestTtlSeconds = requestTtlSeconds;
        this.testPauseAfterRedisMs = Math.max(0, testPauseAfterRedisMs);
        this.activityRateLimit = activityRateLimit;
        this.ipRateLimit = ipRateLimit;
        this.userRateLimit = userRateLimit;
        this.stockBuckets = Math.max(1, stockBuckets);
        this.tokenBucket = tokenBucket;
        this.orderService = orderService;
    }

    public PharmacyRequestService.RequestView reserve(long activityId, Integer requestedQuantity,
                                                       String idempotencyKey, String clientIp) {
        UserDTO user = UserHolder.getUser();
        if (user == null || user.getId() == null) {
            throw new SecurityException("请先登录");
        }
        if (activityId <= 0) {
            throw new IllegalArgumentException("活动编号无效");
        }
        if (tokenBucket != null && !tokenBucket.tryAcquire(activityId)) {
            throw new IllegalArgumentException("请求过于频繁，请稍后重试");
        }
        int quantity = requestedQuantity == null ? 1 : requestedQuantity;
        String requestId = normalizeRequestId(idempotencyKey);
        PharmacyRequestService.Intent intent = requests.createIntent(requestId, activityId,
                user.getId(), quantity, requestTtlSeconds);
        if (!"INITIALIZING".equals(intent.status())) {
            return requests.getRequest(requestId, user.getId());
        }

        long now = LocalDateTime.now(BUSINESS_ZONE).atZone(BUSINESS_ZONE).toEpochSecond();
        long expiresAt = now + requestTtlSeconds;
        String id = Long.toString(activityId);
        String window = Long.toString(now);
        List<String> keys = new ArrayList<>(9 + stockBuckets);
        keys.add("pharmacy:seckill:stock:" + id);
        keys.add("pharmacy:seckill:status:" + id);
        keys.add("pharmacy:seckill:activity:" + id);
        keys.add("pharmacy:seckill:user:" + id);
        keys.add("pharmacy:seckill:reservation:" + requestId);
        keys.add("pharmacy:seckill:pending:" + id);
        keys.add("pharmacy:seckill:rate:activity:" + id + ":" + window);
        keys.add("pharmacy:seckill:rate:ip:" + sha256(clientIp) + ":" + window);
        keys.add("pharmacy:seckill:rate:user:" + id + ":" + user.getId() + ":" + window);
        if (stockBuckets > 1) {
            keys.addAll(ActivityRedisService.stockBucketKeys(activityId, stockBuckets));
        }

        Long code;
        try {
            code = redis.execute(RESERVE_SCRIPT,
                    keys,
                    requestId, user.getId().toString(), Integer.toString(quantity), Long.toString(now),
                    Long.toString(expiresAt), id, "2", Integer.toString(activityRateLimit),
                    Integer.toString(ipRateLimit), Integer.toString(userRateLimit), "604800");
        } catch (RuntimeException ex) {
            if (orderService != null) {
                return fallbackToDbOptimisticReserve(activityId, requestId, user.getId(), ex);
            }
            // Legacy safety path when DB fallback service is not wired.
            log.warn("预约 Redis 结果未知，保留请求供恢复流程核对 requestId={}", requestId, ex);
            return requests.getRequest(requestId, user.getId());
        }

        if (code == null) {
            log.warn("预约 Lua 未返回状态，保留请求供恢复流程核对 requestId={}", requestId);
            return requests.getRequest(requestId, user.getId());
        }
        if (code == 0 || code == 1) {
            if (testPauseAfterRedisMs > 0) {
                try {
                    Thread.sleep(testPauseAfterRedisMs);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("预约故障注入暂停被中断", ex);
                }
            }
            return requests.recordAccepted(requestId, activityId, user.getId(), quantity, intent.expiresAt());
        }

        String failure = switch (code.intValue()) {
            case 2 -> "DUPLICATE_USER";
            case 3 -> "SOLD_OUT";
            case 4 -> "ACTIVITY_UNAVAILABLE";
            case 5 -> "NOT_STARTED";
            case 6 -> "ENDED";
            case 7 -> "RATE_LIMITED";
            default -> "INVALID_OR_INCONSISTENT";
        };
        return requests.rejectInitializing(requestId, failure, activityId, user.getId(), quantity, intent.expiresAt());
    }

    private PharmacyRequestService.RequestView fallbackToDbOptimisticReserve(
            long activityId, String requestId, long userId, RuntimeException redisCause) {
        log.warn("Redis 预约异常，降级为 MySQL 条件乐观更新链路 activityId={} requestId={}",
                activityId, requestId, redisCause);
        if (tokenBucket != null && !tokenBucket.tryAcquireFallback(activityId)) {
            return requests.rejectInitializing(requestId, "RATE_LIMITED");
        }
        requests.acceptForDbFallback(requestId);
        try {
            orderService.createFromRequest(requestId);
        } catch (RuntimeException ex) {
            log.warn("DB 降级建单未成功，标记请求失败 requestId={}", requestId, ex);
            // If createFromRequest rolled back, request stays PROCESSING with reservation_state='NONE';
            // mark it FAILED cleanly if not already terminal.
            PharmacyRequestService.RequestView current = requests.getRequest(requestId, userId);
            if ("PROCESSING".equals(current.status())) {
                requests.failDbFallback(requestId, "SOLD_OUT");
            }
        }
        return requests.getRequest(requestId, userId);
    }

    public PharmacyRequestService.RequestView getRequest(String requestId) {
        UserDTO user = UserHolder.getUser();
        if (user == null || user.getId() == null) {
            throw new SecurityException("请先登录");
        }
        return requests.getRequest(normalizeRequestId(requestId), user.getId());
    }

    private String normalizeRequestId(String raw) {
        if (raw == null || raw.isBlank()) {
            return UUID.randomUUID().toString();
        }
        try {
            return UUID.fromString(raw.trim()).toString();
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Idempotency-Key 必须是 UUID", ex);
        }
    }

    private String sha256(String value) {
        String normalized = value == null || value.isBlank() ? "unknown" : value.trim();
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(normalized.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 不可用", impossible);
        }
    }
}
