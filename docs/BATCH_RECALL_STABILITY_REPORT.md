# Dynamic Expiry & Batch Recall FEFO Stability Report

- Executed via: `mvn --batch-mode test` (`BatchRecallConcurrencyBenchmarkTest`)
- Engine: Embedded H2 (MySQL Mode) with `CHECK` conservation constraints & `FOR UPDATE` row locks
- Total scenarios executed: **120**

## Measured Results

| Stability Suite | Scenarios | Passed | Key Invariant Verified |
| --- | ---: | ---: | --- |
| Concurrent Pickup vs. Recall Lock Race | 40 | 40 | Mutual exclusion via `FOR UPDATE`; `0` frozen-batch pickups |
| Multi-Batch FEFO Split Reallocation | 30 | 30 | Strict `expiry ASC, id ASC` split (`100.00%` success), `0` deadlocks |
| Dynamic Near-Expiry Ban Window (`sale_ban_days`) | 20 | 20 | `0` illegal near-expiry pickups; excluded from FEFO replacement |
| Insufficient Stock -> `MANUAL_INTERVENTION` | 15 | 15 | Auto state downgrade + pickup blocked |
| Duplicate Delivery (3x) & Mid-Run Crash Recovery | 15 | 15 | `0` duplicate migrations; single Outbox event |

## Global Safety Counters

- Illegal frozen / near-expiry pickups: **0**
- Four-account inventory & reservation discrepancies: **0**
- Row-lock deadlocks: **0**
- Duplicate stock migrations under 3x replay: **0**
