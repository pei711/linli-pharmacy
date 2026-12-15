# AI Inbound Approval Safety & Bulkhead Thread-Pool Isolation Report

- Executed via: `mvn --batch-mode test` (`AiInboundSafetyAndBulkheadBenchmarkTest`)

## Suite A: 100 AI Inbound Approval Safety Scenarios (Embedded H2 MySQL Mode)

| Safety Scenario | Count | Passed | Invariant |
| --- | ---: | ---: | --- |
| Valid approvals & dosage unit equivalence (`0.25g` = `250mg`) | 30 | 30 | 0 false rejections |
| Dosage / pack-size mismatch (`0.25g` vs `0.5g`, wrong pack) | 20 | 20 | 0 wrong stock writes |
| Optimistic-lock stale version (`v0` vs `v1`) | 15 | 15 | Stale approval rolled back |
| Concurrent double-click / cross-draft duplicate `receipt_biz_key` | 15 | 15 | Exactly 1 entry per receipt |
| Cross-store unauthorized access | 10 | 10 | Owner isolation enforced |
| Expired date / negative price invalid fields | 10 | 10 | Deterministic validation blocked |
| **Total** | **100** | **100** | **Wrong stock writes: 0** |

## Suite B: Slow AI Bulkhead Isolation Benchmark (12 Web Threads, 120 Bookings, 24 × 1500ms Slow AI Calls)

| Group | Booking P50 (ms) | Booking P99 (ms) | Booking Errors | AI Fast Fallbacks | DB Conns Held During AI Wait |
| --- | ---: | ---: | ---: | ---: | ---: |
| Group A: Baseline (No AI Load) | 32.78 | 59.72 | 0 | — | 0 |
| Group B: Unisolated (Shared 12-Thread Pool) | 3010.96 | 3036.24 | 0 | 0 | — |
| Group C: Bounded Bulkhead (`core=4, queue=4, AbortPolicy, 1000ms timeout`) | 34.34 | 57.25 | 0 | 24 | 0 |
