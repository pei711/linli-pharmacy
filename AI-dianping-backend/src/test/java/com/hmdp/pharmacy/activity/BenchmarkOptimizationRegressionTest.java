package com.hmdp.pharmacy.activity;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmdp.pharmacy.messaging.OutboxStore.OutboxEvent;
import com.hmdp.pharmacy.messaging.OutboxStore;
import org.h2.jdbcx.JdbcConnectionPool;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression tests for the 2026-12-17 benchmark optimizations
 * (docs/PERFORMANCE_BENCHMARK.md): insert-first intent creation, hot-path
 * recordAccepted/rejectInitializing, recovery grace period, and batched
 * Outbox claim/markSent. Semantics must stay identical to the baseline:
 * idempotent replay, single Outbox event per accepted request, and stale
 * INITIALIZING recovery.
 */
class BenchmarkOptimizationRegressionTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private JdbcConnectionPool pool;
    private JdbcTemplate jdbc;
    private PharmacyRequestService requests;
    private OutboxStore outbox;

    @BeforeEach
    void setUp() {
        pool = JdbcConnectionPool.create(
                "jdbc:h2:mem:bench" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE", "sa", "");
        jdbc = new JdbcTemplate(pool);
        jdbc.execute("""
                CREATE TABLE seckill_activity (
                    id BIGINT PRIMARY KEY, status VARCHAR(24) NOT NULL,
                    per_user_limit INT NOT NULL DEFAULT 1,
                    start_at DATETIME NOT NULL, end_at DATETIME NOT NULL,
                    remaining_qty INT NOT NULL DEFAULT 0)
                """);
        jdbc.execute("""
                CREATE TABLE seckill_request (
                    request_id VARCHAR(36) PRIMARY KEY, activity_id BIGINT NOT NULL,
                    user_id BIGINT NOT NULL, quantity INT NOT NULL,
                    status VARCHAR(24) NOT NULL DEFAULT 'INITIALIZING',
                    reservation_state VARCHAR(24) NOT NULL DEFAULT 'NONE',
                    order_no VARCHAR(40) NULL, expires_at DATETIME NOT NULL,
                    failure_code VARCHAR(48) NULL,
                    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP)
                """);
        jdbc.execute("""
                CREATE TABLE outbox_event (
                    id VARCHAR(36) PRIMARY KEY, dedupe_key VARCHAR(160) NOT NULL,
                    aggregate_type VARCHAR(48) NOT NULL, aggregate_id VARCHAR(80) NOT NULL,
                    event_type VARCHAR(96) NOT NULL, payload VARCHAR(2000) NOT NULL,
                    status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
                    attempt_count INT NOT NULL DEFAULT 0,
                    available_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    locked_by VARCHAR(80) NULL, locked_at DATETIME NULL,
                    sent_at DATETIME NULL, last_error VARCHAR(500) NULL,
                    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP)
                """);
        LocalDateTime now = LocalDateTime.now(ZONE);
        jdbc.update("INSERT INTO seckill_activity(id,status,per_user_limit,start_at,end_at,remaining_qty) " +
                        "VALUES (1,'PUBLISHED',1,?,?,100)",
                now.minusHours(1), now.plusHours(1));
        requests = new PharmacyRequestService(jdbc, new ObjectMapper());
        outbox = new OutboxStore(jdbc);
    }

    @AfterEach
    void tearDown() {
        pool.dispose();
    }

    @Test
    void hotPathRecordAcceptedIsIdempotentAndWritesSingleOutboxEvent() {
        String requestId = UUID.randomUUID().toString();
        PharmacyRequestService.Intent intent = requests.createIntent(requestId, 1L, 42L, 1, 3600);
        assertTrue(intent.created());

        PharmacyRequestService.RequestView first = requests.recordAccepted(
                requestId, 1L, 42L, 1, intent.expiresAt());
        assertEquals("PROCESSING", first.status());

        // Replay (recovery job racing the request thread) must not duplicate the event.
        PharmacyRequestService.RequestView replay = requests.recordAccepted(
                requestId, 1L, 42L, 1, intent.expiresAt());
        assertEquals("PROCESSING", replay.status());
        Integer events = jdbc.queryForObject(
                "SELECT COUNT(*) FROM outbox_event WHERE aggregate_id=?", Integer.class, requestId);
        assertEquals(1, events);
    }

    @Test
    void createIntentReplayReturnsExistingWithoutDuplicateRow() {
        String requestId = UUID.randomUUID().toString();
        requests.createIntent(requestId, 1L, 42L, 1, 3600);
        PharmacyRequestService.Intent replay = requests.createIntent(requestId, 1L, 42L, 1, 3600);
        assertEquals("INITIALIZING", replay.status());
        Integer rows = jdbc.queryForObject(
                "SELECT COUNT(*) FROM seckill_request WHERE request_id=?", Integer.class, requestId);
        assertEquals(1, rows);
    }

    @Test
    void recoveryCandidatesRespectInitializingGracePeriod() {
        LocalDateTime now = LocalDateTime.now(ZONE);
        jdbc.update("INSERT INTO seckill_request(request_id,activity_id,user_id,quantity,status,expires_at,created_at) " +
                        "VALUES ('fresh',1,1,1,'INITIALIZING',?,?)", now.plusHours(1), now);
        jdbc.update("INSERT INTO seckill_request(request_id,activity_id,user_id,quantity,status,expires_at,created_at) " +
                        "VALUES ('stale',1,2,1,'INITIALIZING',?,?)", now.plusHours(1), now.minusMinutes(5));

        List<PharmacyRequestService.RequestCandidate> candidates =
                requests.findRecoveryCandidates(100, 30);
        assertEquals(1, candidates.size());
        assertEquals("stale", candidates.get(0).requestId());
    }

    @Test
    void outboxClaimAndMarkSentBatchRoundTrip() {
        for (int i = 0; i < 5; i++) {
            jdbc.update("INSERT INTO outbox_event(id,dedupe_key,aggregate_type,aggregate_id,event_type,payload) " +
                            "VALUES (?,?,?,?,?,?)",
                    UUID.randomUUID().toString(), "k" + i, "SECKILL_REQUEST", "r" + i,
                    "PHARMACY_SECKILL_REQUESTED", "{}");
        }
        List<OutboxEvent> claimed = outbox.claim(200, "relay-test");
        assertEquals(5, claimed.size());
        outbox.markSentBatch(claimed.stream().map(OutboxEvent::id).toList(), "relay-test");
        Integer sent = jdbc.queryForObject(
                "SELECT COUNT(*) FROM outbox_event WHERE status='SENT'", Integer.class);
        assertEquals(5, sent);
        assertTrue(outbox.claim(200, "relay-test").isEmpty());
    }
}
