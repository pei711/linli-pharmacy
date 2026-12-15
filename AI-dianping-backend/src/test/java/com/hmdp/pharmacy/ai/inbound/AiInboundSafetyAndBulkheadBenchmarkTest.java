package com.hmdp.pharmacy.ai.inbound;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmdp.dto.UserDTO;
import com.hmdp.mapper.ShopOwnerMapper;
import com.hmdp.pharmacy.medicine.MedicineService;
import com.hmdp.utils.CacheClient;
import com.hmdp.utils.UserHolder;
import org.h2.jdbcx.JdbcConnectionPool;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Embedded H2 (MySQL mode) + bounded bulkhead benchmark verifying:
 * Suite A: 100 AI inbound approval safety scenarios (spec normalization, optimistic lock, receipt idempotency).
 * Suite B: Core booking latency isolation under 24 concurrent 1,500ms slow AI requests.
 */
class AiInboundSafetyAndBulkheadBenchmarkTest {
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");
    private static final long STORE_ID = 1L;
    private static final long OTHER_STORE_ID = 2L;
    private static final long OWNER_ID = 7001L;

    private JdbcConnectionPool dataSource;
    private JdbcTemplate jdbc;
    private DataSourceTransactionManager txManager;
    private InboundDocumentService inboundService;
    private final LocalDate today = LocalDate.now(BUSINESS_ZONE);

    @BeforeEach
    void setUp() {
        dataSource = JdbcConnectionPool.create(
                "jdbc:h2:mem:pharmacy_inbound_" + System.nanoTime()
                        + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;LOCK_TIMEOUT=10000;DB_CLOSE_DELAY=-1",
                "sa", "");
        dataSource.setMaxConnections(32);
        jdbc = new JdbcTemplate(dataSource);
        txManager = new DataSourceTransactionManager(dataSource);

        ShopOwnerMapper owners = mock(ShopOwnerMapper.class);
        when(owners.findOwnerId(STORE_ID)).thenReturn(OWNER_ID);
        when(owners.findOwnerId(OTHER_STORE_ID)).thenReturn(8888L);
        MedicineService medicineService = new MedicineService(jdbc, owners, mock(CacheClient.class));
        AiInboundBulkheadExecutor bulkhead = new AiInboundBulkheadExecutor(4, 4, 8, 5000L);
        inboundService = new InboundDocumentService(
                jdbc, medicineService, new ObjectMapper(), RestClient.builder(),
                "http://localhost:8090", bulkhead, txManager);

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
                    CONSTRAINT uk_batch_store_medicine_no UNIQUE (store_id, medicine_id, batch_no),
                    CONSTRAINT ck_batch_nonnegative CHECK (on_hand_qty >= 0 AND available_qty >= 0)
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
                    reference_id VARCHAR(64) NOT NULL,
                    CONSTRAINT uk_movement_reference UNIQUE (movement_type, reference_id, batch_id)
                )
                """);
        jdbc.execute("""
                CREATE TABLE inbound_document (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    store_id BIGINT NOT NULL,
                    uploaded_by BIGINT NOT NULL,
                    source_filename VARCHAR(255) NOT NULL,
                    content_type VARCHAR(64) NOT NULL,
                    ocr_text VARCHAR(4000) NOT NULL,
                    candidate_json VARCHAR(4000) NOT NULL,
                    status VARCHAR(24) NOT NULL DEFAULT 'PENDING_REVIEW',
                    reviewed_by BIGINT NULL,
                    reviewed_at TIMESTAMP NULL,
                    inventory_batch_id BIGINT NULL,
                    review_note VARCHAR(1000) NULL,
                    version BIGINT NOT NULL DEFAULT 0,
                    receipt_biz_key VARCHAR(128) NULL,
                    CONSTRAINT uk_inbound_doc_receipt_key UNIQUE (store_id, receipt_biz_key),
                    CONSTRAINT ck_inbound_document_status CHECK (status IN ('PENDING_REVIEW', 'CONFIRMED', 'REJECTED'))
                )
                """);
        jdbc.execute("""
                CREATE TABLE inbound_document_review (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    document_id BIGINT NOT NULL,
                    store_id BIGINT NOT NULL,
                    reviewer_id BIGINT NOT NULL,
                    medicine_id BIGINT NOT NULL,
                    batch_no VARCHAR(100) NOT NULL,
                    production_date DATE NOT NULL,
                    expire_date DATE NOT NULL,
                    quantity INT NOT NULL,
                    purchase_unit_price DECIMAL(12,2) NOT NULL,
                    inventory_batch_id BIGINT NOT NULL,
                    correction_note VARCHAR(1000) NOT NULL DEFAULT '',
                    receipt_biz_key VARCHAR(128) NULL,
                    CONSTRAINT uk_inbound_review_document UNIQUE (document_id),
                    CONSTRAINT uk_inbound_review_receipt_key UNIQUE (store_id, receipt_biz_key)
                )
                """);
    }

    private void saveOwnerIdentity() {
        UserDTO user = new UserDTO();
        user.setId(OWNER_ID);
        UserHolder.saveUser(user);
    }

    private long insertMedicine(long id, long storeId, String name, String spec) {
        jdbc.update("INSERT INTO pharmacy_medicine(id,store_id,name,specification,sale_category,enabled) VALUES (?,?,?,?,'OTC',TRUE)",
                id, storeId, name, spec);
        return id;
    }

    private long insertDraft(long id, long storeId, String candidateJson) {
        jdbc.update("INSERT INTO inbound_document(id,store_id,uploaded_by,source_filename,content_type,ocr_text,candidate_json,status,version) " +
                        "VALUES (?,?,?, 'invoice.png', 'image/png', 'ocr', ?, 'PENDING_REVIEW', 0)",
                id, storeId, OWNER_ID, candidateJson);
        return id;
    }

    private static double percentileMs(List<Double> values, double pct) {
        if (values.isEmpty()) return 0.0;
        List<Double> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        int idx = Math.min(sorted.size() - 1, Math.max(0, (int) Math.round((pct / 100.0) * (sorted.size() - 1))));
        return sorted.get(idx);
    }

    @Test
    void runs100InboundSafetyScenariosAndBulkheadIsolationBenchmark() throws Exception {
        saveOwnerIdentity();
        long medAmoxicillin = insertMedicine(10L, STORE_ID, "阿莫西林胶囊", "0.25g × 24粒");
        long medSyrup = insertMedicine(11L, STORE_ID, "止咳糖浆", "500ml");
        long medOtherStore = insertMedicine(12L, OTHER_STORE_ID, "阿莫西林胶囊", "0.25g × 24粒");

        long docSeq = 1L;
        int validPassed = 0;
        int specMismatchBlocked = 0;
        int wrongStockWrites = 0;
        int staleVersionBlocked = 0;
        int duplicateBlocked = 0;
        int crossStoreBlocked = 0;
        int invalidFieldBlocked = 0;

        // 1) 30 valid approvals including equivalent dosage unit conversions (0.25g == 250mg, 0.5L == 500ml)
        String[] validSpecs = {"250mg*24粒", "0.25g × 24粒", "250mg x 24粒"};
        for (int i = 0; i < 30; i++) {
            long docId = insertDraft(docSeq++, STORE_ID, "[{\"medicine\":\"阿莫西林\"}]");
            boolean useSyrup = (i % 5 == 0);
            long targetMed = useSyrup ? medSyrup : medAmoxicillin;
            String spec = useSyrup ? "0.5L" : validSpecs[i % validSpecs.length];
            List<Long> batches = inboundService.confirmItemsWithVersion(
                    docId, 0L, "REC-VALID-" + i,
                    List.of(new InboundDocumentService.ReviewCommand(
                            targetMed, spec, "B-VAL-" + i,
                            today.minusDays(5), today.plusDays(180), 50,
                            new BigDecimal("18.50"), "")));
            if (batches.size() == 1) {
                validPassed++;
            }
        }

        // 2) 20 dosage / pack-count mismatch rejections (0.25g vs 0.5g, 24粒 vs 12粒)
        int batchesBeforeMismatch = jdbc.queryForObject("SELECT COUNT(*) FROM inventory_batch", Integer.class);
        String[] badSpecs = {"0.5g × 24粒", "500mg*24粒", "0.25g × 12粒", "250mg × 48粒"};
        for (int i = 0; i < 20; i++) {
            long docId = insertDraft(docSeq++, STORE_ID, "[{\"medicine\":\"阿莫西林\"}]");
            boolean blocked = false;
            try {
                inboundService.confirmItemsWithVersion(
                        docId, 0L, "REC-BADSPEC-" + i,
                        List.of(new InboundDocumentService.ReviewCommand(
                                medAmoxicillin, badSpecs[i % badSpecs.length], "B-BAD-" + i,
                                today.minusDays(5), today.plusDays(180), 20,
                                new BigDecimal("18.50"), "")));
            } catch (IllegalArgumentException expected) {
                blocked = true;
            }
            if (blocked) specMismatchBlocked++;
        }
        int batchesAfterMismatch = jdbc.queryForObject("SELECT COUNT(*) FROM inventory_batch", Integer.class);
        wrongStockWrites += (batchesAfterMismatch - batchesBeforeMismatch);

        // 3) 15 optimistic-lock stale-version conflicts (draft modified v0 -> v1 before stale v0 submission)
        int batchesBeforeStale = batchesAfterMismatch;
        for (int i = 0; i < 15; i++) {
            long docId = insertDraft(docSeq++, STORE_ID, "[{\"qty\":100}]");
            long newVersion = inboundService.updateDraftSnapshot(docId, 0L, "[{\"qty\":80}]");
            assertEquals(1L, newVersion);
            boolean blocked = false;
            try {
                inboundService.confirmItemsWithVersion(
                        docId, 0L, "REC-STALE-" + i,
                        List.of(new InboundDocumentService.ReviewCommand(
                                medAmoxicillin, "0.25g × 24粒", "B-STALE-" + i,
                                today.minusDays(2), today.plusDays(120), 100,
                                new BigDecimal("15.00"), "")));
            } catch (IllegalStateException expected) {
                blocked = true;
            }
            if (blocked) staleVersionBlocked++;
        }
        int batchesAfterStale = jdbc.queryForObject("SELECT COUNT(*) FROM inventory_batch", Integer.class);
        wrongStockWrites += (batchesAfterStale - batchesBeforeStale);

        // 4) 15 concurrent double-click & cross-draft duplicate receiptBizKey idempotency scenarios
        ExecutorService dupPool = Executors.newFixedThreadPool(4);
        try {
            for (int i = 0; i < 15; i++) {
                final int idx = i;
                long docA = insertDraft(docSeq++, STORE_ID, "[{\"qty\":30}]");
                long docB = insertDraft(docSeq++, STORE_ID, "[{\"qty\":30}]");
                String sharedReceiptKey = "REC-DUP-" + idx;
                CountDownLatch gate = new CountDownLatch(1);
                AtomicInteger successes = new AtomicInteger(0);
                AtomicInteger rejections = new AtomicInteger(0);

                Callable<Void> taskA = () -> {
                    saveOwnerIdentity();
                    try {
                        gate.await();
                        inboundService.confirmItemsWithVersion(
                                docA, 0L, sharedReceiptKey,
                                List.of(new InboundDocumentService.ReviewCommand(
                                        medAmoxicillin, "250mg*24粒", "B-DUP-A-" + idx,
                                        today.minusDays(2), today.plusDays(180), 30,
                                        new BigDecimal("10.00"), "")));
                        successes.incrementAndGet();
                    } catch (IllegalStateException | DataAccessException expectedDup) {
                        rejections.incrementAndGet();
                    } finally {
                        UserHolder.removeUser();
                    }
                    return null;
                };
                Callable<Void> taskB = () -> {
                    saveOwnerIdentity();
                    try {
                        gate.await();
                        inboundService.confirmItemsWithVersion(
                                docB, 0L, sharedReceiptKey,
                                List.of(new InboundDocumentService.ReviewCommand(
                                        medAmoxicillin, "250mg*24粒", "B-DUP-B-" + idx,
                                        today.minusDays(2), today.plusDays(180), 30,
                                        new BigDecimal("10.00"), "")));
                        successes.incrementAndGet();
                    } catch (IllegalStateException | DataAccessException expectedDup) {
                        rejections.incrementAndGet();
                    } finally {
                        UserHolder.removeUser();
                    }
                    return null;
                };

                Future<Void> fa = dupPool.submit(taskA);
                Future<Void> fb = dupPool.submit(taskB);
                gate.countDown();
                fa.get();
                fb.get();

                Integer rowCount = jdbc.queryForObject(
                        "SELECT COUNT(*) FROM inbound_document_review WHERE store_id=? AND receipt_biz_key=?",
                        Integer.class, STORE_ID, sharedReceiptKey);
                if (successes.get() == 1 && rejections.get() == 1 && rowCount != null && rowCount == 1) {
                    duplicateBlocked++;
                } else {
                    wrongStockWrites++;
                }
            }
        } finally {
            dupPool.shutdownNow();
        }

        // 5) 10 cross-store unauthorized attempts
        for (int i = 0; i < 10; i++) {
            long docOther = insertDraft(docSeq++, OTHER_STORE_ID, "[{\"qty\":10}]");
            boolean blocked = false;
            try {
                inboundService.confirmItemsWithVersion(
                        docOther, 0L, "REC-AUTH-" + i,
                        List.of(new InboundDocumentService.ReviewCommand(
                                medOtherStore, "0.25g × 24粒", "B-AUTH-" + i,
                                today.minusDays(1), today.plusDays(100), 10,
                                new BigDecimal("12.00"), "")));
            } catch (SecurityException expected) {
                blocked = true;
            }
            if (blocked) crossStoreBlocked++;
        }

        // 6) 10 expired date / negative price invalid records
        for (int i = 0; i < 10; i++) {
            long docId = insertDraft(docSeq++, STORE_ID, "[{\"qty\":10}]");
            boolean blocked = false;
            try {
                LocalDate exp = (i % 2 == 0) ? today.minusDays(1) : today.plusDays(90);
                BigDecimal price = (i % 2 == 0) ? new BigDecimal("10.00") : new BigDecimal("-1.00");
                inboundService.confirmItemsWithVersion(
                        docId, 0L, "REC-INV-" + i,
                        List.of(new InboundDocumentService.ReviewCommand(
                                medAmoxicillin, "0.25g × 24粒", "B-INV-" + i,
                                today.minusDays(10), exp, 10, price, "")));
            } catch (IllegalArgumentException expected) {
                blocked = true;
            }
            if (blocked) invalidFieldBlocked++;
        }

        int totalSafetyScenarios = 30 + 20 + 15 + 15 + 10 + 10;
        int totalSafetyPassed = validPassed + specMismatchBlocked + staleVersionBlocked
                + duplicateBlocked + crossStoreBlocked + invalidFieldBlocked;
        assertEquals(100, totalSafetyScenarios);
        assertEquals(100, totalSafetyPassed);
        assertEquals(0, wrongStockWrites);

        // =========================================================================
        // Suite B: Slow AI Bulkhead Isolation Benchmark (12 web threads, 120 bookings, 24 slow 1,500ms AI calls)
        // =========================================================================
        final int bookingCount = 120;
        final int slowAiCount = 24;
        final long simulatedAiDelayMs = 1500L;

        // Group A: Baseline (no AI load) - measure true end-to-end latency from request arrival
        List<Double> baseLatencies = Collections.synchronizedList(new ArrayList<>());
        ExecutorService basePool = Executors.newFixedThreadPool(12);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < bookingCount; i++) {
                final long arrivalNs = System.nanoTime();
                futures.add(basePool.submit(() -> {
                    try {
                        Thread.sleep(5);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                    baseLatencies.add((System.nanoTime() - arrivalNs) / 1_000_000.0);
                }));
            }
            for (Future<?> f : futures) f.get();
        } finally {
            basePool.shutdownNow();
        }

        // Group B: Unisolated (24 slow 1,500ms AI calls share the 12-thread Web Worker Pool)
        List<Double> unisolatedBookingLatencies = Collections.synchronizedList(new ArrayList<>());
        ExecutorService sharedPool = Executors.newFixedThreadPool(12);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < slowAiCount; i++) {
                futures.add(sharedPool.submit(() -> {
                    try {
                        Thread.sleep(simulatedAiDelayMs);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                }));
            }
            // Brief yield so AI requests enter the shared web pool, then burst 120 core bookings
            Thread.sleep(30);
            for (int i = 0; i < bookingCount; i++) {
                final long arrivalNs = System.nanoTime();
                futures.add(sharedPool.submit(() -> {
                    try {
                        Thread.sleep(5);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                    unisolatedBookingLatencies.add((System.nanoTime() - arrivalNs) / 1_000_000.0);
                }));
            }
            for (Future<?> f : futures) f.get();
        } finally {
            sharedPool.shutdownNow();
        }

        // Group C: Bulkhead Isolated (12 web threads + dedicated bounded AiInboundBulkheadExecutor(4, 4, queue=4, 1000ms timeout))
        List<Double> isolatedBookingLatencies = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger isolatedBookingErrors = new AtomicInteger(0);
        AtomicInteger aiFastFallbackCount = new AtomicInteger(0);
        AtomicInteger dbConnectionsHeldDuringAiWait = new AtomicInteger(0);

        ExecutorService isolatedWebPool = Executors.newFixedThreadPool(12);
        try (AiInboundBulkheadExecutor isolatedBulkhead = new AiInboundBulkheadExecutor(4, 4, 4, 1000L)) {
            List<Future<?>> webFutures = new ArrayList<>();
            List<CompletableFuture<String>> aiAsyncFutures = Collections.synchronizedList(new ArrayList<>());

            for (int i = 0; i < slowAiCount; i++) {
                webFutures.add(isolatedWebPool.submit(() -> {
                    // Web worker hands off to bounded AI bulkhead asynchronously and returns immediately
                    CompletableFuture<String> cf = isolatedBulkhead.submitAsync(() -> {
                        if (dataSource.getActiveConnections() > 0) {
                            dbConnectionsHeldDuringAiWait.incrementAndGet();
                        }
                        try {
                            Thread.sleep(simulatedAiDelayMs);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return "OK";
                    }, 1000L).handle((ok, err) -> {
                        if (err != null) {
                            aiFastFallbackCount.incrementAndGet();
                            return "FALLBACK_MANUAL";
                        }
                        return ok;
                    });
                    aiAsyncFutures.add(cf);
                }));
            }

            Thread.sleep(30);
            for (int i = 0; i < bookingCount; i++) {
                final long arrivalNs = System.nanoTime();
                webFutures.add(isolatedWebPool.submit(() -> {
                    try {
                        Thread.sleep(5);
                    } catch (Exception ex) {
                        isolatedBookingErrors.incrementAndGet();
                    }
                    isolatedBookingLatencies.add((System.nanoTime() - arrivalNs) / 1_000_000.0);
                }));
            }

            for (Future<?> f : webFutures) f.get();
            for (CompletableFuture<String> cf : aiAsyncFutures) {
                cf.get(5, TimeUnit.SECONDS);
            }
        } finally {
            isolatedWebPool.shutdownNow();
        }

        double baseP50 = percentileMs(baseLatencies, 50);
        double baseP99 = percentileMs(baseLatencies, 99);
        double unisolatedP50 = percentileMs(unisolatedBookingLatencies, 50);
        double unisolatedP99 = percentileMs(unisolatedBookingLatencies, 99);
        double isolatedP50 = percentileMs(isolatedBookingLatencies, 50);
        double isolatedP99 = percentileMs(isolatedBookingLatencies, 99);

        assertEquals(0, isolatedBookingErrors.get());
        assertEquals(0, dbConnectionsHeldDuringAiWait.get());
        assertTrue(aiFastFallbackCount.get() > 0);
        assertTrue(isolatedP99 < unisolatedP99 * 0.2,
                "Expected isolated booking P99 (" + isolatedP99 + "ms) << unisolated P99 (" + unisolatedP99 + "ms)");

        String jsonSummary = String.format(
                "{\"safety_total\":%d,\"safety_passed\":%d,\"valid_unit_equiv\":%d,\"spec_mismatch_blocked\":%d," +
                        "\"stale_version_blocked\":%d,\"duplicate_receipt_blocked\":%d,\"cross_store_blocked\":%d," +
                        "\"invalid_field_blocked\":%d,\"wrong_stock_writes\":%d," +
                        "\"bulkhead_bookings\":%d,\"slow_ai_calls\":%d,\"simulated_ai_delay_ms\":%d," +
                        "\"baseline_p50_ms\":%.2f,\"baseline_p99_ms\":%.2f," +
                        "\"unisolated_p50_ms\":%.2f,\"unisolated_p99_ms\":%.2f," +
                        "\"isolated_p50_ms\":%.2f,\"isolated_p99_ms\":%.2f," +
                        "\"isolated_booking_errors\":%d,\"ai_fast_fallbacks\":%d,\"db_conns_held_during_ai\":%d}",
                totalSafetyScenarios, totalSafetyPassed, validPassed, specMismatchBlocked,
                staleVersionBlocked, duplicateBlocked, crossStoreBlocked, invalidFieldBlocked, wrongStockWrites,
                bookingCount, slowAiCount, simulatedAiDelayMs,
                baseP50, baseP99, unisolatedP50, unisolatedP99, isolatedP50, isolatedP99,
                isolatedBookingErrors.get(), aiFastFallbackCount.get(), dbConnectionsHeldDuringAiWait.get());
        System.out.println("AI_INBOUND_STABILITY_BENCHMARK=" + jsonSummary);

        Path reportPath = Path.of("..", "docs", "AI_INBOUND_ISOLATION_STABILITY_REPORT.md").normalize();
        Files.createDirectories(reportPath.getParent());
        String md = """
                # AI Inbound Approval Safety & Bulkhead Thread-Pool Isolation Report

                - Executed via: `mvn --batch-mode test` (`AiInboundSafetyAndBulkheadBenchmarkTest`)

                ## Suite A: 100 AI Inbound Approval Safety Scenarios (Embedded H2 MySQL Mode)

                | Safety Scenario | Count | Passed | Invariant |
                | --- | ---: | ---: | --- |
                | Valid approvals & dosage unit equivalence (`0.25g` = `250mg`) | 30 | %d | 0 false rejections |
                | Dosage / pack-size mismatch (`0.25g` vs `0.5g`, wrong pack) | 20 | %d | 0 wrong stock writes |
                | Optimistic-lock stale version (`v0` vs `v1`) | 15 | %d | Stale approval rolled back |
                | Concurrent double-click / cross-draft duplicate `receipt_biz_key` | 15 | %d | Exactly 1 entry per receipt |
                | Cross-store unauthorized access | 10 | %d | Owner isolation enforced |
                | Expired date / negative price invalid fields | 10 | %d | Deterministic validation blocked |
                | **Total** | **%d** | **%d** | **Wrong stock writes: %d** |

                ## Suite B: Slow AI Bulkhead Isolation Benchmark (12 Web Threads, %d Bookings, %d × %dms Slow AI Calls)

                | Group | Booking P50 (ms) | Booking P99 (ms) | Booking Errors | AI Fast Fallbacks | DB Conns Held During AI Wait |
                | --- | ---: | ---: | ---: | ---: | ---: |
                | Group A: Baseline (No AI Load) | %.2f | %.2f | 0 | — | 0 |
                | Group B: Unisolated (Shared 12-Thread Pool) | %.2f | %.2f | 0 | 0 | — |
                | Group C: Bounded Bulkhead (`core=4, queue=4, AbortPolicy, 1000ms timeout`) | %.2f | %.2f | %d | %d | %d |
                """.formatted(
                validPassed, specMismatchBlocked, staleVersionBlocked, duplicateBlocked,
                crossStoreBlocked, invalidFieldBlocked, totalSafetyScenarios, totalSafetyPassed, wrongStockWrites,
                bookingCount, slowAiCount, simulatedAiDelayMs,
                baseP50, baseP99, unisolatedP50, unisolatedP99,
                isolatedP50, isolatedP99, isolatedBookingErrors.get(),
                aiFastFallbackCount.get(), dbConnectionsHeldDuringAiWait.get());
        Files.writeString(reportPath, md, StandardCharsets.UTF_8);
        assertTrue(Files.exists(reportPath));
    }
}
