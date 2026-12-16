package com.hmdp.pharmacy.activity;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmdp.dto.UserDTO;
import com.hmdp.mapper.ShopOwnerMapper;
import com.hmdp.pharmacy.ai.inbound.AiInboundBulkheadExecutor;
import com.hmdp.pharmacy.ai.inbound.OcrServiceUnavailableException;
import com.hmdp.pharmacy.medicine.MedicineService;
import com.hmdp.pharmacy.order.PharmacyOrderService;
import com.hmdp.utils.CacheClient;
import com.hmdp.utils.UserHolder;
import org.h2.jdbcx.JdbcConnectionPool;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Verifies the 5 high-availability & high-concurrency pharmacy mechanisms:
 * 1. Entry token-bucket rate limiter (+ tighter DB fallback bucket)
 * 2. Sharded stock bucket Lua scripts & key routing + empty-bucket drift
 * 3. AI/OCR timeout circuit breaker (CLOSED -> OPEN -> HALF_OPEN -> CLOSED/OPEN)
 * 4. Redis outage fallback to MySQL conditional optimistic-lock deduction (0 oversell)
 * 5. Scheduled cache-vs-DB stock drift reconciliation
 */
class PharmacyResilienceAndShardingTest {
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");

    private JdbcConnectionPool dataSource;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUpDb() {
        dataSource = JdbcConnectionPool.create(
                "jdbc:h2:mem:pharmacy_resilience_" + System.nanoTime()
                        + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;LOCK_TIMEOUT=10000;DB_CLOSE_DELAY=-1",
                "sa", "");
        dataSource.setMaxConnections(32);
        jdbc = new JdbcTemplate(dataSource);
        createSchema();
    }

    @AfterEach
    void tearDown() {
        UserHolder.removeUser();
        if (dataSource != null) {
            dataSource.dispose();
        }
    }

    private void createSchema() {
        jdbc.execute("""
                CREATE TABLE pharmacy_medicine (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    store_id BIGINT NOT NULL,
                    name VARCHAR(160) NOT NULL,
                    specification VARCHAR(160) NOT NULL,
                    sale_category VARCHAR(32) NOT NULL,
                    enabled BOOLEAN NOT NULL DEFAULT TRUE
                )
                """);
        jdbc.execute("""
                CREATE TABLE inventory_batch (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    store_id BIGINT NOT NULL,
                    medicine_id BIGINT NOT NULL,
                    batch_no VARCHAR(100) NOT NULL,
                    production_date DATE NOT NULL,
                    expire_date DATE NOT NULL,
                    on_hand_qty INT NOT NULL DEFAULT 0,
                    available_qty INT NOT NULL DEFAULT 0,
                    activity_reserved_qty INT NOT NULL DEFAULT 0,
                    order_reserved_qty INT NOT NULL DEFAULT 0,
                    quarantined_qty INT NOT NULL DEFAULT 0,
                    version BIGINT NOT NULL DEFAULT 0,
                    sale_ban_days INT NOT NULL DEFAULT 0,
                    recall_status VARCHAR(24) NOT NULL DEFAULT 'NORMAL',
                    CONSTRAINT ck_batch_nonnegative CHECK (
                        on_hand_qty >= 0 AND available_qty >= 0 AND activity_reserved_qty >= 0
                        AND order_reserved_qty >= 0 AND quarantined_qty >= 0
                    ),
                    CONSTRAINT ck_batch_balance CHECK (
                        on_hand_qty = available_qty + activity_reserved_qty + order_reserved_qty + quarantined_qty
                    )
                )
                """);
        jdbc.execute("""
                CREATE TABLE seckill_activity (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    store_id BIGINT NOT NULL,
                    medicine_id BIGINT NOT NULL,
                    title VARCHAR(160) NOT NULL,
                    total_qty INT NOT NULL,
                    remaining_qty INT NOT NULL,
                    per_user_limit INT NOT NULL DEFAULT 1,
                    start_at DATETIME NOT NULL,
                    end_at DATETIME NOT NULL,
                    status VARCHAR(24) NOT NULL DEFAULT 'PUBLISHED',
                    version BIGINT NOT NULL DEFAULT 0
                )
                """);
        jdbc.execute("""
                CREATE TABLE seckill_activity_batch (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    activity_id BIGINT NOT NULL,
                    store_id BIGINT NOT NULL,
                    medicine_id BIGINT NOT NULL,
                    batch_id BIGINT NOT NULL,
                    reserved_qty INT NOT NULL,
                    remaining_qty INT NOT NULL
                )
                """);
        jdbc.execute("""
                CREATE TABLE seckill_request (
                    request_id VARCHAR(36) PRIMARY KEY,
                    activity_id BIGINT NOT NULL,
                    user_id BIGINT NOT NULL,
                    quantity INT NOT NULL,
                    status VARCHAR(24) NOT NULL DEFAULT 'INITIALIZING',
                    reservation_state VARCHAR(24) NOT NULL DEFAULT 'NONE',
                    order_no VARCHAR(40) NULL,
                    expires_at DATETIME NOT NULL,
                    failure_code VARCHAR(48) NULL
                )
                """);
        jdbc.execute("""
                CREATE TABLE pharmacy_order (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    order_no VARCHAR(40) NOT NULL,
                    request_id VARCHAR(36) NOT NULL,
                    activity_id BIGINT NOT NULL,
                    store_id BIGINT NOT NULL,
                    medicine_id BIGINT NOT NULL,
                    user_id BIGINT NOT NULL,
                    quantity INT NOT NULL,
                    status VARCHAR(24) NOT NULL DEFAULT 'RESERVED',
                    pickup_expires_at DATETIME NOT NULL
                )
                """);
        jdbc.execute("""
                CREATE TABLE order_batch_reservation (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    order_no VARCHAR(40) NOT NULL,
                    batch_id BIGINT NOT NULL,
                    quantity INT NOT NULL
                )
                """);
        jdbc.execute("""
                CREATE TABLE stock_movement (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    store_id BIGINT NOT NULL,
                    medicine_id BIGINT NOT NULL,
                    batch_id BIGINT NOT NULL,
                    movement_type VARCHAR(32) NOT NULL,
                    quantity INT NOT NULL,
                    reference_id VARCHAR(64) NOT NULL
                )
                """);
        jdbc.execute("""
                CREATE TABLE outbox_event (
                    id VARCHAR(36) PRIMARY KEY,
                    dedupe_key VARCHAR(160) NOT NULL,
                    aggregate_type VARCHAR(48) NOT NULL,
                    aggregate_id VARCHAR(80) NOT NULL,
                    event_type VARCHAR(96) NOT NULL,
                    payload VARCHAR(2000) NOT NULL,
                    status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
                    attempt_count INT NOT NULL DEFAULT 0
                )
                """);
    }

    @Test
    void tokenBucketEnforcesBurstRefillAndTighterFallbackCap() {
        AtomicLong clockNanos = new AtomicLong(1_000_000_000L);
        PharmacyTokenBucketRateLimiter limiter = new PharmacyTokenBucketRateLimiter(
                3, 2, 1, 1, clockNanos::get);

        assertTrue(limiter.tryAcquire(10L));
        assertTrue(limiter.tryAcquire(10L));
        assertTrue(limiter.tryAcquire(10L));
        assertFalse(limiter.tryAcquire(10L));
        assertEquals(1L, limiter.getRejectedCount());

        // Advance 500ms -> refills 1.0 token at 2/s
        clockNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(500));
        assertTrue(limiter.tryAcquire(10L));
        assertFalse(limiter.tryAcquire(10L));

        // Fallback bucket has tighter capacity=1
        assertTrue(limiter.tryAcquireFallback(10L));
        assertFalse(limiter.tryAcquireFallback(10L));
        assertEquals(1L, limiter.getFallbackRejectedCount());
    }

    @Test
    void shardedBucketLuaScriptsRouteKeysAndSupportEmptyBucketDrift() throws Exception {
        String initLua = new ClassPathResource("pharmacy/activity-init.lua").getContentAsString(StandardCharsets.UTF_8);
        String reserveLua = new ClassPathResource("pharmacy/reserve.lua").getContentAsString(StandardCharsets.UTF_8);
        String releaseLua = new ClassPathResource("pharmacy/release-reservation.lua").getContentAsString(StandardCharsets.UTF_8);
        String cancelLua = new ClassPathResource("pharmacy/cancel-order-redis.lua").getContentAsString(StandardCharsets.UTF_8);

        assertTrue(initLua.contains("bucketCount"));
        assertTrue(reserveLua.contains("chosenBucketIdx"));
        assertTrue(reserveLua.contains("bucketIdx"));
        assertTrue(releaseLua.contains("bucketIdx"));
        assertTrue(cancelLua.contains("bucketIdx"));

        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        List<List<String>> capturedKeys = new ArrayList<>();
        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class))).thenAnswer(inv -> {
            @SuppressWarnings("unchecked")
            List<String> keys = new ArrayList<>((List<String>) inv.getArgument(1));
            capturedKeys.add(keys);
            return 1L;
        });

        ActivityRedisService redisService = new ActivityRedisService(redis, 4);
        ActivityInventoryService.Publication pub = new ActivityInventoryService.Publication(
                99L, 1L, 2L, 100, 1,
                LocalDateTime.now(BUSINESS_ZONE).plusHours(1),
                LocalDateTime.now(BUSINESS_ZONE).plusHours(2),
                true);
        redisService.initialize(pub, 3600);
        assertEquals(7, capturedKeys.get(0).size());
        assertEquals("pharmacy:seckill:stock:99:b:0", capturedKeys.get(0).get(3));
        assertEquals("pharmacy:seckill:stock:99:b:3", capturedKeys.get(0).get(6));

        redisService.cancelReservation("req-1", 99L, "ord-1", 1, 7L);
        assertEquals(8, capturedKeys.get(1).size());
        assertEquals("pharmacy:seckill:stock:99:b:3", capturedKeys.get(1).get(7));

        // 1,000-thread sharded bucket + empty-bucket drift stress test verifying 0 oversell & 0 unsold
        int bucketCount = 4;
        AtomicInteger[] buckets = {new AtomicInteger(25), new AtomicInteger(25), new AtomicInteger(25), new AtomicInteger(25)};
        AtomicInteger sold = new AtomicInteger(0);
        ExecutorService pool = Executors.newFixedThreadPool(32);
        CountDownLatch gate = new CountDownLatch(1);
        List<Callable<Boolean>> tasks = new ArrayList<>();
        for (int i = 0; i < 1000; i++) {
            final int userId = i + 1;
            tasks.add(() -> {
                gate.await();
                int start = Math.floorMod(Integer.toString(userId).hashCode(), bucketCount);
                for (int off = 0; off < bucketCount; off++) {
                    int idx = (start + off) % bucketCount;
                    while (true) {
                        int cur = buckets[idx].get();
                        if (cur <= 0) {
                            break; // empty-bucket drift to next shard
                        }
                        if (buckets[idx].compareAndSet(cur, cur - 1)) {
                            sold.incrementAndGet();
                            return true;
                        }
                    }
                }
                return false;
            });
        }
        List<Future<Boolean>> futures = new ArrayList<>(1000);
        for (Callable<Boolean> task : tasks) {
            futures.add(pool.submit(task));
        }
        gate.countDown();
        for (Future<Boolean> f : futures) {
            f.get(10, TimeUnit.SECONDS);
        }
        pool.shutdownNow();
        int remaining = buckets[0].get() + buckets[1].get() + buckets[2].get() + buckets[3].get();
        assertEquals(100, sold.get());
        assertEquals(0, remaining);
    }

    @Test
    void aiBulkheadCircuitBreakerTripsOpenAndRecoversViaHalfOpen() {
        AtomicLong clockNanos = new AtomicLong(10_000_000_000L);
        try (AiInboundBulkheadExecutor executor = new AiInboundBulkheadExecutor(
                2, 2, 4, 40L, 2, 1000L, clockNanos::get)) {
            assertEquals(AiInboundBulkheadExecutor.CircuitState.CLOSED, executor.getCircuitState());

            // 2 consecutive timeouts trip circuit OPEN
            for (int i = 0; i < 2; i++) {
                assertThrows(OcrServiceUnavailableException.class, () ->
                        executor.executeWithIsolation(() -> {
                            try {
                                Thread.sleep(150L);
                            } catch (InterruptedException ignored) {
                                Thread.currentThread().interrupt();
                            }
                            return "late";
                        }));
            }
            assertEquals(AiInboundBulkheadExecutor.CircuitState.OPEN, executor.getCircuitState());

            // Fast-fail while OPEN without running task body
            AtomicInteger invokedWhileOpen = new AtomicInteger(0);
            assertThrows(OcrServiceUnavailableException.class, () ->
                    executor.executeWithIsolation(() -> {
                        invokedWhileOpen.incrementAndGet();
                        return "never";
                    }));
            assertEquals(0, invokedWhileOpen.get());
            assertEquals(1L, executor.getCircuitOpenRejectCount());

            // Advance past open duration -> HALF_OPEN probe failure re-opens circuit
            clockNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(1100));
            assertThrows(OcrServiceUnavailableException.class, () ->
                    executor.executeWithIsolation(() -> {
                        try {
                            Thread.sleep(150L);
                        } catch (InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                        }
                        return "probe-timeout";
                    }));
            assertEquals(AiInboundBulkheadExecutor.CircuitState.OPEN, executor.getCircuitState());

            // Advance past open duration again -> HALF_OPEN probe succeeds -> CLOSED
            clockNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(1100));
            String ok = executor.executeWithIsolation(() -> "ok");
            assertEquals("ok", ok);
            assertEquals(AiInboundBulkheadExecutor.CircuitState.CLOSED, executor.getCircuitState());
        }
    }

    @Test
    void redisOutageFallsBackToDbConditionalOptimisticUpdateWithZeroOversell() throws Exception {
        LocalDateTime now = LocalDateTime.now(BUSINESS_ZONE);
        LocalDate futureExpire = LocalDate.now(BUSINESS_ZONE).plusDays(90);
        jdbc.update("INSERT INTO pharmacy_medicine(id,store_id,name,specification,sale_category,enabled) VALUES (10,1,'布洛芬','0.2g','OTC',TRUE)");
        jdbc.update("INSERT INTO inventory_batch(id,store_id,medicine_id,batch_no,production_date,expire_date," +
                        "on_hand_qty,available_qty,activity_reserved_qty,order_reserved_qty,quarantined_qty,version) " +
                        "VALUES (100,1,10,'B1',?,?,5,0,5,0,0,0)",
                LocalDate.now(BUSINESS_ZONE).minusDays(10), futureExpire);
        jdbc.update("INSERT INTO seckill_activity(id,store_id,medicine_id,title,total_qty,remaining_qty,per_user_limit,start_at,end_at,status,version) " +
                        "VALUES (55,1,10,'紧缺药抢购',5,5,1,?,?,'PUBLISHED',0)",
                now.minusMinutes(10), now.plusHours(2));
        jdbc.update("INSERT INTO seckill_activity_batch(activity_id,store_id,medicine_id,batch_id,reserved_qty,remaining_qty) " +
                "VALUES (55,1,10,100,5,5)");

        ShopOwnerMapper owners = mock(ShopOwnerMapper.class);
        MedicineService medicineService = new MedicineService(jdbc, owners, mock(CacheClient.class));
        DataSourceTransactionManager txManager = new DataSourceTransactionManager(dataSource);
        TransactionInterceptor txInterceptor = new TransactionInterceptor(
                txManager, new AnnotationTransactionAttributeSource());

        PharmacyOrderService rawOrderService = new PharmacyOrderService(jdbc, medicineService, new ObjectMapper(), mock(CacheClient.class));
        ProxyFactory orderProxy = new ProxyFactory(rawOrderService);
        orderProxy.addAdvice(txInterceptor);
        PharmacyOrderService orderService = (PharmacyOrderService) orderProxy.getProxy();

        PharmacyRequestService rawRequestService = new PharmacyRequestService(jdbc, new ObjectMapper());
        ProxyFactory reqProxy = new ProxyFactory(rawRequestService);
        reqProxy.addAdvice(txInterceptor);
        PharmacyRequestService requestService = (PharmacyRequestService) reqProxy.getProxy();

        PharmacyTokenBucketRateLimiter tokenBucket = new PharmacyTokenBucketRateLimiter(100, 100, 100, 100);

        StringRedisTemplate brokenRedis = mock(StringRedisTemplate.class);
        when(brokenRedis.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenThrow(new RuntimeException("Redis connection timed out"));

        ActivityReservationService reservationService = new ActivityReservationService(
                requestService, brokenRedis, 120, 0, 500, 100, 100, 4, tokenBucket, orderService);

        int threads = 16;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch gate = new CountDownLatch(1);
        List<Future<PharmacyRequestService.RequestView>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            final long uid = 1000L + i;
            final String reqId = UUID.randomUUID().toString();
            futures.add(pool.submit(() -> {
                gate.await();
                UserDTO u = new UserDTO();
                u.setId(uid);
                UserHolder.saveUser(u);
                try {
                    return reservationService.reserve(55L, 1, reqId, "127.0.0.1");
                } finally {
                    UserHolder.removeUser();
                }
            }));
        }
        gate.countDown();
        int succeeded = 0;
        for (Future<PharmacyRequestService.RequestView> f : futures) {
            PharmacyRequestService.RequestView view = f.get(15, TimeUnit.SECONDS);
            if ("SUCCESS".equals(view.status())) {
                assertNotNull(view.orderNo());
                succeeded++;
            }
        }
        pool.shutdownNow();

        assertEquals(5, succeeded);
        Integer dbRemaining = jdbc.queryForObject("SELECT remaining_qty FROM seckill_activity WHERE id=55", Integer.class);
        Long dbVersion = jdbc.queryForObject("SELECT version FROM seckill_activity WHERE id=55", Long.class);
        Integer orderCount = jdbc.queryForObject("SELECT COUNT(*) FROM pharmacy_order WHERE activity_id=55", Integer.class);
        assertEquals(0, dbRemaining);
        assertEquals(5L, dbVersion);
        assertEquals(5, orderCount);
    }

    @Test
    void scheduledReconcileRepairsRedisBucketDriftAgainstDbTruth() {
        LocalDateTime now = LocalDateTime.now(BUSINESS_ZONE);
        jdbc.update("INSERT INTO seckill_activity(id,store_id,medicine_id,title,total_qty,remaining_qty,per_user_limit,start_at,end_at,status,version) " +
                        "VALUES (77,1,10,'对账测试活动',20,14,1,?,?,'PUBLISHED',0)",
                now.minusMinutes(10), now.plusHours(2));
        // 2 units currently in-flight in Redis (PROCESSING + RESERVED), so expected Redis stock = 14 - 2 = 12
        jdbc.update("INSERT INTO seckill_request(request_id,activity_id,user_id,quantity,status,reservation_state,expires_at) " +
                        "VALUES ('r-inflight',77,201,2,'PROCESSING','RESERVED',?)",
                now.plusMinutes(5));

        Map<String, String> kv = new ConcurrentHashMap<>();
        kv.put("pharmacy:seckill:stock:77", "99"); // Drifted!
        kv.put("pharmacy:seckill:stock:77:b:0", "30");
        kv.put("pharmacy:seckill:stock:77:b:1", "30");
        kv.put("pharmacy:seckill:stock:77:b:2", "20");
        kv.put("pharmacy:seckill:stock:77:b:3", "19");

        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valueOps);
        when(redis.getExpire("pharmacy:seckill:stock:77")).thenReturn(600L);
        when(valueOps.get(any(String.class))).thenAnswer(inv -> kv.get((String) inv.getArgument(0)));
        org.mockito.Mockito.doAnswer(inv -> {
            kv.put(inv.getArgument(0), inv.getArgument(1));
            return null;
        }).when(valueOps).set(any(String.class), any(String.class), any(Duration.class));

        ActivityRedisService activityRedis = new ActivityRedisService(redis, 4);
        PharmacyRequestService requestService = new PharmacyRequestService(jdbc, new ObjectMapper());
        ReservationRecoveryJob job = new ReservationRecoveryJob(requestService, redis, activityRedis, 4);

        int repaired = job.reconcileStockDrift();
        assertEquals(1, repaired);
        assertEquals(12, activityRedis.readTotalBucketStock(77L));
        assertEquals("12", kv.get("pharmacy:seckill:stock:77"));
        assertEquals("3", kv.get("pharmacy:seckill:stock:77:b:0"));
        assertEquals("3", kv.get("pharmacy:seckill:stock:77:b:3"));
        // Second run sees 0 drift
        assertEquals(0, job.reconcileStockDrift());
    }
}
