package com.hmdp.pharmacy.inventory;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/** Computes a reservation plan; the caller must lock and update batches in one transaction. */
public final class FefoAllocator {
    private FefoAllocator() { }

    public record Batch(long id, LocalDate expiry, int available, boolean quarantined) {
        public Batch {
            if (id <= 0 || expiry == null || available < 0) {
                throw new IllegalArgumentException("Invalid inventory batch");
            }
        }
    }

    public record SaleableBatch(long id, LocalDate expiry, int available, boolean quarantined,
                                boolean frozen, int saleBanDays) {
        public SaleableBatch {
            if (id <= 0 || expiry == null || available < 0 || saleBanDays < 0) {
                throw new IllegalArgumentException("Invalid saleable inventory batch");
            }
        }

        public boolean isSaleableOn(LocalDate today) {
            return !quarantined && !frozen && available > 0 && !expiry.isBefore(today.plusDays(saleBanDays));
        }
    }

    public record Allocation(long batchId, int quantity) { }

    /** Expiry date is inclusive; a batch expired before today is not saleable. */
    public static List<Allocation> plan(List<Batch> lockedBatches, int quantity, LocalDate today) {
        Objects.requireNonNull(lockedBatches, "lockedBatches");
        List<SaleableBatch> saleable = lockedBatches.stream()
                .map(b -> new SaleableBatch(b.id(), b.expiry(), b.available(), b.quarantined(), false, 0))
                .toList();
        return planSaleable(saleable, quantity, today);
    }

    /** FEFO plan enforcing quarantine, recall freeze, and per-batch near-expiry sale-ban window. */
    public static List<Allocation> planSaleable(List<SaleableBatch> lockedBatches, int quantity, LocalDate today) {
        Objects.requireNonNull(lockedBatches, "lockedBatches");
        Objects.requireNonNull(today, "today");
        if (quantity <= 0) {
            throw new IllegalArgumentException("Quantity must be positive");
        }
        if (lockedBatches.stream().map(SaleableBatch::id).distinct().count() != lockedBatches.size()) {
            throw new IllegalArgumentException("Duplicate batch ID");
        }
        List<SaleableBatch> eligible = lockedBatches.stream()
                .filter(batch -> batch.isSaleableOn(today))
                .sorted(Comparator.comparing(SaleableBatch::expiry).thenComparingLong(SaleableBatch::id))
                .toList();
        List<Allocation> allocations = new ArrayList<>();
        int remaining = quantity;
        for (SaleableBatch batch : eligible) {
            int selected = Math.min(remaining, batch.available());
            allocations.add(new Allocation(batch.id(), selected));
            remaining -= selected;
            if (remaining == 0) {
                return List.copyOf(allocations);
            }
        }
        throw new InsufficientStockException();
    }

    public static final class InsufficientStockException extends RuntimeException {
        public InsufficientStockException() {
            super("Insufficient saleable inventory");
        }
    }
}
