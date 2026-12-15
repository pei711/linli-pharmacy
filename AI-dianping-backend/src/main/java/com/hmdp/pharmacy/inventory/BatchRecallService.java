package com.hmdp.pharmacy.inventory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmdp.pharmacy.catalog.PharmacyCatalogService;
import com.hmdp.pharmacy.medicine.MedicineService;
import com.hmdp.utils.CacheClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Coordinates dynamic-expiry enforcement, recall batch freezing, and per-order short-transaction FEFO reallocation.
 */
@Service
public class BatchRecallService {
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");

    private final JdbcTemplate jdbc;
    private final MedicineService medicines;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate txTemplate;
    private final CacheClient cache;

    @Autowired
    public BatchRecallService(JdbcTemplate jdbc, MedicineService medicines, ObjectMapper objectMapper,
                              PlatformTransactionManager transactionManager,
                              @Autowired(required = false) CacheClient cache) {
        this.jdbc = jdbc;
        this.medicines = medicines;
        this.objectMapper = objectMapper;
        this.txTemplate = new TransactionTemplate(transactionManager);
        this.cache = cache;
    }

    public RecallSummary initiateAndProcessRecall(long storeId, long batchId, String recallId, String reason) {
        RecallFreezeResult freeze = freezeBatchAndPublishRecall(storeId, batchId, recallId, reason);
        return processRecallReallocations(freeze.recallId(), freeze.batchId());
    }

    public RecallFreezeResult freezeBatchAndPublishRecall(long storeId, long batchId, String recallId, String reason) {
        medicines.requireOwner(storeId);
        if (batchId <= 0 || recallId == null || recallId.isBlank() || recallId.length() > 64) {
            throw new IllegalArgumentException("召回参数无效");
        }
        String normalizedRecallId = recallId.trim();
        String rawReason = (reason == null || reason.isBlank()) ? "BATCH_RECALL" : reason.trim();
        String finalReason = rawReason.length() > 255 ? rawReason.substring(0, 255) : rawReason;

        return txTemplate.execute(status -> {
            BatchRow batch = jdbc.query(
                            "SELECT id,store_id,medicine_id,expire_date,on_hand_qty,available_qty,activity_reserved_qty," +
                                    "order_reserved_qty,quarantined_qty,sale_ban_days,recall_status " +
                                    "FROM inventory_batch WHERE id=? AND store_id=? FOR UPDATE",
                            (rs, rowNum) -> new BatchRow(
                                    rs.getLong("id"), rs.getLong("store_id"), rs.getLong("medicine_id"),
                                    rs.getDate("expire_date").toLocalDate(), rs.getInt("on_hand_qty"),
                                    rs.getInt("available_qty"), rs.getInt("activity_reserved_qty"),
                                    rs.getInt("order_reserved_qty"), rs.getInt("quarantined_qty"),
                                    rs.getInt("sale_ban_days"), rs.getString("recall_status")),
                            batchId, storeId)
                    .stream().findFirst().orElseThrow(() -> new IllegalArgumentException("批次不存在或不属于该门店"));

            Integer existing = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM batch_recall_event WHERE recall_id=?",
                    Integer.class, normalizedRecallId);
            if (existing != null && existing > 0) {
                return new RecallFreezeResult(normalizedRecallId, storeId, batch.medicineId(), batchId, 0, true);
            }

            jdbc.update("INSERT INTO batch_recall_event(recall_id,store_id,medicine_id,batch_id,reason,status) " +
                            "VALUES (?,?,?,?,?,'OPEN')",
                    normalizedRecallId, storeId, batch.medicineId(), batchId, finalReason);

            int movedToQuarantine = batch.availableQty() + batch.activityReservedQty();
            int changed = jdbc.update(
                    "UPDATE inventory_batch SET available_qty=0,activity_reserved_qty=0," +
                            "quarantined_qty=quarantined_qty+?,recall_status='FROZEN',version=version+1 " +
                            "WHERE id=? AND store_id=?",
                    movedToQuarantine, batchId, storeId);
            if (changed != 1) {
                throw new IllegalStateException("冻结批次库存失败");
            }
            if (movedToQuarantine > 0) {
                jdbc.update("INSERT INTO stock_movement(store_id,medicine_id,batch_id,movement_type,quantity,reference_id) " +
                                "VALUES (?,?,?,'RECALL_FREEZE',?,?)",
                        storeId, batch.medicineId(), batchId, movedToQuarantine, "RECALL:FREEZE:" + normalizedRecallId);
            }
            insertOutbox("pharmacy.batch.recalled.v1", "INVENTORY_BATCH", String.valueOf(batchId),
                    "batch-recall:" + normalizedRecallId,
                    Map.of("recallId", normalizedRecallId, "storeId", storeId,
                            "medicineId", batch.medicineId(), "batchId", batchId, "reason", finalReason));
            invalidateCatalogAfterCommit(storeId);
            return new RecallFreezeResult(normalizedRecallId, storeId, batch.medicineId(), batchId, movedToQuarantine, false);
        });
    }

    public RecallSummary processRecallReallocations(String recallId, long recalledBatchId) {
        List<String> orderNos = jdbc.queryForList(
                "SELECT order_no FROM order_batch_reservation WHERE batch_id=? ORDER BY order_no",
                String.class, recalledBatchId);
        List<OrderReallocationOutcome> outcomes = new ArrayList<>();
        for (String orderNo : orderNos) {
            outcomes.add(reallocateSingleOrder(recallId, recalledBatchId, orderNo));
        }
        return finalizeRecallSummary(recallId, recalledBatchId, outcomes);
    }

    public RecallSummary finalizeRecallSummary(String recallId, long recalledBatchId,
                                               List<OrderReallocationOutcome> outcomes) {
        int manualCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM batch_recall_order_log WHERE recall_id=? AND action='MANUAL_INTERVENTION'",
                Integer.class, recallId);
        int reallocatedCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM batch_recall_order_log WHERE recall_id=? AND action='REALLOCATED'",
                Integer.class, recallId);
        int postPickupTraceCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM batch_recall_order_log WHERE recall_id=? AND action='POST_PICKUP_TRACE'",
                Integer.class, recallId);
        String finalStatus = manualCount > 0 ? "PARTIAL_MANUAL" : "COMPLETED";
        jdbc.update("UPDATE batch_recall_event SET status=?,completed_at=? WHERE recall_id=?",
                finalStatus, LocalDateTime.now(BUSINESS_ZONE), recallId);
        return new RecallSummary(recallId, recalledBatchId, finalStatus, reallocatedCount, manualCount,
                postPickupTraceCount, outcomes);
    }

    /** Executes one order's FEFO migration in an isolated short transaction with ascending batch-id lock order. */
    public OrderReallocationOutcome reallocateSingleOrder(String recallId, long recalledBatchId, String orderNo) {
        return txTemplate.execute(status -> {
            Integer logged = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM batch_recall_order_log WHERE recall_id=? AND order_no=?",
                    Integer.class, recallId, orderNo);
            if (logged != null && logged > 0) {
                return new OrderReallocationOutcome(orderNo, "SKIPPED_IDEMPOTENT", 0);
            }

            OrderHeader order = jdbc.query(
                            "SELECT order_no,store_id,medicine_id,quantity,status FROM pharmacy_order WHERE order_no=? FOR UPDATE",
                            (rs, rowNum) -> new OrderHeader(
                                    rs.getString("order_no"), rs.getLong("store_id"),
                                    rs.getLong("medicine_id"), rs.getInt("quantity"), rs.getString("status")),
                            orderNo)
                    .stream().findFirst().orElse(null);
            if (order == null) {
                return new OrderReallocationOutcome(orderNo, "MISSING_ORDER", 0);
            }
            if ("COMPLETED".equals(order.status())) {
                jdbc.update("INSERT INTO batch_recall_order_log(recall_id,order_no,action,old_batch_id,new_batch_detail,quantity) " +
                                "VALUES (?,?,'POST_PICKUP_TRACE',?,?,?)",
                        recallId, orderNo, recalledBatchId, "COMPLETED_BEFORE_RECALL", order.quantity());
                return new OrderReallocationOutcome(orderNo, "POST_PICKUP_TRACE", order.quantity());
            }
            if (!"RESERVED".equals(order.status())) {
                return new OrderReallocationOutcome(orderNo, "SKIPPED_NON_RESERVED", 0);
            }

            Integer reservedQty = jdbc.query(
                            "SELECT quantity FROM order_batch_reservation WHERE order_no=? AND batch_id=? FOR UPDATE",
                            (rs, rowNum) -> rs.getInt("quantity"), orderNo, recalledBatchId)
                    .stream().findFirst().orElse(null);
            if (reservedQty == null || reservedQty <= 0) {
                return new OrderReallocationOutcome(orderNo, "SKIPPED_NO_RESERVATION", 0);
            }

            // Lock all batches for this store+medicine in ascending id order to match PharmacyOrderService.pickUp().
            List<BatchRow> lockedBatches = jdbc.query(
                    "SELECT id,store_id,medicine_id,expire_date,on_hand_qty,available_qty,activity_reserved_qty," +
                            "order_reserved_qty,quarantined_qty,sale_ban_days,recall_status " +
                            "FROM inventory_batch WHERE store_id=? AND medicine_id=? ORDER BY id FOR UPDATE",
                    (rs, rowNum) -> new BatchRow(
                            rs.getLong("id"), rs.getLong("store_id"), rs.getLong("medicine_id"),
                            rs.getDate("expire_date").toLocalDate(), rs.getInt("on_hand_qty"),
                            rs.getInt("available_qty"), rs.getInt("activity_reserved_qty"),
                            rs.getInt("order_reserved_qty"), rs.getInt("quarantined_qty"),
                            rs.getInt("sale_ban_days"), rs.getString("recall_status")),
                    order.storeId(), order.medicineId());

            List<FefoAllocator.SaleableBatch> candidates = lockedBatches.stream()
                    .filter(b -> b.id() != recalledBatchId)
                    .map(b -> new FefoAllocator.SaleableBatch(
                            b.id(), b.expireDate(), b.availableQty(),
                            b.quarantinedQty() > 0,
                            !"NORMAL".equalsIgnoreCase(b.recallStatus()),
                            b.saleBanDays()))
                    .toList();

            LocalDate today = LocalDate.now(BUSINESS_ZONE);
            List<FefoAllocator.Allocation> plan;
            try {
                plan = FefoAllocator.planSaleable(candidates, reservedQty, today);
            } catch (FefoAllocator.InsufficientStockException insufficient) {
                int quarantinedChanged = jdbc.update(
                        "UPDATE inventory_batch SET order_reserved_qty=order_reserved_qty-?," +
                                "quarantined_qty=quarantined_qty+?,version=version+1 " +
                                "WHERE id=? AND order_reserved_qty>=?",
                        reservedQty, reservedQty, recalledBatchId, reservedQty);
                if (quarantinedChanged != 1) {
                    throw new IllegalStateException("召回批次转隔离库存失败");
                }
                jdbc.update("DELETE FROM order_batch_reservation WHERE order_no=? AND batch_id=?",
                        orderNo, recalledBatchId);
                jdbc.update("UPDATE pharmacy_order SET status='MANUAL_INTERVENTION' WHERE order_no=? AND status='RESERVED'",
                        orderNo);
                jdbc.update("INSERT INTO stock_movement(store_id,medicine_id,batch_id,movement_type,quantity,reference_id) " +
                                "VALUES (?,?,?,'RECALL_MANUAL_HOLD',?,?)",
                        order.storeId(), order.medicineId(), recalledBatchId, reservedQty,
                        "RECALL:HOLD:" + recallId + ":" + orderNo);
                jdbc.update("INSERT INTO batch_recall_order_log(recall_id,order_no,action,old_batch_id,new_batch_detail,quantity) " +
                                "VALUES (?,?,'MANUAL_INTERVENTION',?,?,?)",
                        recallId, orderNo, recalledBatchId, "INSUFFICIENT_REPLACEMENT", reservedQty);
                invalidateCatalogAfterCommit(order.storeId());
                return new OrderReallocationOutcome(orderNo, "MANUAL_INTERVENTION", reservedQty);
            }

            int oldBatchChanged = jdbc.update(
                    "UPDATE inventory_batch SET order_reserved_qty=order_reserved_qty-?," +
                            "quarantined_qty=quarantined_qty+?,version=version+1 " +
                            "WHERE id=? AND order_reserved_qty>=?",
                    reservedQty, reservedQty, recalledBatchId, reservedQty);
            if (oldBatchChanged != 1) {
                throw new IllegalStateException("召回批次释放预留库存失败");
            }
            jdbc.update("DELETE FROM order_batch_reservation WHERE order_no=? AND batch_id=?",
                    orderNo, recalledBatchId);
            jdbc.update("INSERT INTO stock_movement(store_id,medicine_id,batch_id,movement_type,quantity,reference_id) " +
                            "VALUES (?,?,?,'RECALL_RELEASE_OLD',?,?)",
                    order.storeId(), order.medicineId(), recalledBatchId, reservedQty,
                    "RECALL:RELEASE:" + recallId + ":" + orderNo);

            for (FefoAllocator.Allocation alloc : plan) {
                int newBatchChanged = jdbc.update(
                        "UPDATE inventory_batch SET available_qty=available_qty-?," +
                                "order_reserved_qty=order_reserved_qty+?,version=version+1 " +
                                "WHERE id=? AND available_qty>=? AND quarantined_qty=0 AND recall_status='NORMAL'",
                        alloc.quantity(), alloc.quantity(), alloc.batchId(), alloc.quantity());
                if (newBatchChanged != 1) {
                    throw new IllegalStateException("替代批次并发扣减失败，事务回滚");
                }
                int updatedExisting = jdbc.update(
                        "UPDATE order_batch_reservation SET quantity=quantity+? WHERE order_no=? AND batch_id=?",
                        alloc.quantity(), orderNo, alloc.batchId());
                if (updatedExisting == 0) {
                    jdbc.update("INSERT INTO order_batch_reservation(order_no,batch_id,quantity) VALUES (?,?,?)",
                            orderNo, alloc.batchId(), alloc.quantity());
                }
                jdbc.update("INSERT INTO stock_movement(store_id,medicine_id,batch_id,movement_type,quantity,reference_id) " +
                                "VALUES (?,?,?,'RECALL_REALLOC_IN',?,?)",
                        order.storeId(), order.medicineId(), alloc.batchId(), alloc.quantity(),
                        "RECALL:ALLOC:" + recallId + ":" + orderNo);
            }

            String detail = plan.stream()
                    .map(a -> a.batchId() + "x" + a.quantity())
                    .collect(Collectors.joining(","));
            jdbc.update("INSERT INTO batch_recall_order_log(recall_id,order_no,action,old_batch_id,new_batch_detail,quantity) " +
                            "VALUES (?,?,'REALLOCATED',?,?,?)",
                    recallId, orderNo, recalledBatchId, detail, reservedQty);
            invalidateCatalogAfterCommit(order.storeId());
            return new OrderReallocationOutcome(orderNo, "REALLOCATED", reservedQty);
        });
    }

    private void invalidateCatalogAfterCommit(long storeId) {
        if (cache == null) {
            return;
        }
        cache.deleteAfterCommit(PharmacyCatalogService.medicinesCacheKey(storeId));
        cache.deleteAfterCommit(PharmacyCatalogService.activitiesCacheKey(storeId));
    }

    private void insertOutbox(String eventType, String aggregateType, String aggregateId,
                              String dedupeKey, Object payload) {
        try {
            jdbc.update("INSERT INTO outbox_event(id,dedupe_key,aggregate_type,aggregate_id,event_type,payload) " +
                            "VALUES (?,?,?,?,?,?)",
                    UUID.randomUUID().toString(), dedupeKey, aggregateType, aggregateId, eventType,
                    objectMapper.writeValueAsString(payload));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("召回事件序列化失败", ex);
        }
    }

    public record RecallFreezeResult(String recallId, long storeId, long medicineId, long batchId,
                                     int movedToQuarantine, boolean alreadyExisted) { }

    public record OrderReallocationOutcome(String orderNo, String outcome, int quantity) { }

    public record RecallSummary(String recallId, long batchId, String status, int reallocatedOrders,
                                int manualInterventionOrders, int postPickupTraceOrders,
                                List<OrderReallocationOutcome> outcomes) { }

    private record BatchRow(long id, long storeId, long medicineId, LocalDate expireDate, int onHandQty,
                            int availableQty, int activityReservedQty, int orderReservedQty,
                            int quarantinedQty, int saleBanDays, String recallStatus) { }

    private record OrderHeader(String orderNo, long storeId, long medicineId, int quantity, String status) { }
}
