package com.hmdp.pharmacy.activity;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

@Slf4j
@Component
@ConditionalOnProperty(name = "app.pharmacy.seckill.enabled", havingValue = "true")
public class ReservationRecoveryJob {
    private static final DefaultRedisScript<Long> RELEASE_SCRIPT = new DefaultRedisScript<>();

    static {
        RELEASE_SCRIPT.setLocation(new ClassPathResource("pharmacy/release-reservation.lua"));
        RELEASE_SCRIPT.setResultType(Long.class);
    }

    private final PharmacyRequestService requests;
    private final StringRedisTemplate redis;
    private final ActivityRedisService activityRedis;
    private final int stockBuckets;
    private final int initializingGraceSeconds;

    public ReservationRecoveryJob(PharmacyRequestService requests, StringRedisTemplate redis) {
        this(requests, redis, new ActivityRedisService(redis), ActivityRedisService.DEFAULT_STOCK_BUCKETS, 30);
    }

    public ReservationRecoveryJob(PharmacyRequestService requests, StringRedisTemplate redis,
                                  ActivityRedisService activityRedis, int stockBuckets) {
        this(requests, redis, activityRedis, stockBuckets, 30);
    }

    @Autowired
    public ReservationRecoveryJob(
            PharmacyRequestService requests,
            StringRedisTemplate redis,
            ActivityRedisService activityRedis,
            @Value("${app.pharmacy.seckill.stock-buckets:" + ActivityRedisService.DEFAULT_STOCK_BUCKETS + "}") int stockBuckets,
            @Value("${app.pharmacy.seckill.recovery-initializing-grace-seconds:30}") int initializingGraceSeconds) {
        this.requests = requests;
        this.redis = redis;
        this.activityRedis = activityRedis;
        this.stockBuckets = Math.max(1, stockBuckets);
        this.initializingGraceSeconds = Math.max(0, initializingGraceSeconds);
    }

    @Scheduled(fixedDelayString = "${app.pharmacy.seckill.reconciliation-delay-ms:5000}")
    public void reconcile() {
        final List<PharmacyRequestService.RequestCandidate> candidates;
        try {
            candidates = requests.findRecoveryCandidates(100, initializingGraceSeconds);
        } catch (RuntimeException ex) {
            log.error("读取待恢复的药房预约请求失败", ex);
            return;
        }
        for (PharmacyRequestService.RequestCandidate candidate : candidates) {
            try {
                reconcile(candidate);
            } catch (RuntimeException ex) {
                log.error("恢复药房预约请求失败 requestId={}", candidate.requestId(), ex);
            }
        }
    }

    /** Periodically detects and repairs drift between Redis sharded stock buckets and MySQL remaining quota. */
    @Scheduled(fixedDelayString = "${app.pharmacy.seckill.drift-reconcile-delay-ms:15000}")
    public int reconcileStockDrift() {
        final List<PharmacyRequestService.ActivityStockSnapshot> snapshots;
        try {
            snapshots = requests.findPublishedActivityStockSnapshots();
        } catch (RuntimeException ex) {
            log.error("读取已发布活动库存快照失败", ex);
            return 0;
        }
        int repaired = 0;
        for (PharmacyRequestService.ActivityStockSnapshot snap : snapshots) {
            try {
                Integer actualRedisStock = activityRedis.readTotalBucketStock(snap.activityId());
                if (actualRedisStock == null) {
                    continue;
                }
                int expectedRedisStock = Math.max(0, snap.dbRemainingQty() - snap.inFlightRedisReservedQty());
                // INITIALIZING requests may already have deducted Redis stock without yet
                // being counted as in-flight in MySQL, and the DB snapshot and Redis read
                // are not atomic with each other. Rewriting buckets mid-flight therefore
                // chases a moving target and can itself create drift (observed as a
                // persistent off-by-one after drain). Only two repairs are safe:
                //  1. Redis holds MORE than DB can explain (oversell risk): clamp down.
                //  2. Activity is quiescent (nothing in flight): full alignment.
                // Redis holding less is conservative (at most temporary under-selling)
                // and is left for the quiescent repair.
                boolean quiescent = snap.inFlightRedisReservedQty() == 0 && snap.initializingQty() == 0;
                boolean inflated = actualRedisStock > expectedRedisStock + snap.initializingQty();
                if (quiescent ? actualRedisStock != expectedRedisStock : inflated) {
                    activityRedis.syncBucketStock(snap.activityId(), expectedRedisStock);
                    repaired++;
                    log.warn("检测到活动库存缓存与数据库偏差并已补偿对齐 activityId={} actualRedis={} expectedRedis={}",
                            snap.activityId(), actualRedisStock, expectedRedisStock);
                }
            } catch (RuntimeException ex) {
                log.error("对账活动缓存偏差失败 activityId={}", snap.activityId(), ex);
            }
        }
        return repaired;
    }

    private void reconcile(PharmacyRequestService.RequestCandidate candidate) {
        if ("RELEASE_PENDING".equals(candidate.reservationState())) {
            release(candidate);
            return;
        }
        String redisState = (String) redis.opsForHash().get(
                "pharmacy:seckill:reservation:" + candidate.requestId(), "state");
        boolean redisReservationExists = "PROCESSING".equals(redisState);
        boolean expired = !candidate.expiresAt().isAfter(java.time.LocalDateTime.now(java.time.ZoneId.of("Asia/Shanghai")));

        if ("INITIALIZING".equals(candidate.status())) {
            if (redisReservationExists && !expired) {
                // Repairs a crash after Lua accepted stock but before the MySQL Outbox transaction.
                requests.recordAccepted(candidate.requestId());
                return;
            }
            if (expired && requests.expire(candidate.requestId(), "INITIALIZING", redisReservationExists)
                    && redisReservationExists) {
                release(candidate);
            }
            return;
        }
        if ("PROCESSING".equals(candidate.status()) && expired
                && requests.expire(candidate.requestId(), "PROCESSING", true)) {
            release(candidate);
        }
    }

    private void release(PharmacyRequestService.RequestCandidate candidate) {
        String activityId = Long.toString(candidate.activityId());
        String requestId = candidate.requestId();
        List<String> keys = new ArrayList<>(6 + stockBuckets);
        keys.add("pharmacy:seckill:stock:" + activityId);
        keys.add("pharmacy:seckill:status:" + activityId);
        keys.add("pharmacy:seckill:activity:" + activityId);
        keys.add("pharmacy:seckill:user:" + activityId);
        keys.add("pharmacy:seckill:reservation:" + requestId);
        keys.add("pharmacy:seckill:pending:" + activityId);
        if (stockBuckets > 1) {
            keys.addAll(ActivityRedisService.stockBucketKeys(candidate.activityId(), stockBuckets));
        }
        Long result = redis.execute(RELEASE_SCRIPT,
                keys,
                requestId, Long.toString(candidate.userId()));
        if (result != null && result == 1L) {
            requests.markReleased(requestId);
        } else {
            log.error("预约补偿未能安全返还 Redis 预占，保留 RELEASE_PENDING requestId={} code={}", requestId, result);
        }
    }
}
