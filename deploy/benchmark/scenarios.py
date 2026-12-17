"""Scenario drivers used for the benchmark report.

Usage:
  python3 scenarios.py ladder <tag>     # scenario A VU ladder (stock abundant)
  python3 scenarios.py scarce <tag>     # scenario B 1000-grab-100 + 10000-grab-1000
  python3 scenarios.py bucket-a <buckets> <tag>  # scenario A 100VU (app already restarted)
Each run waits for async terminal state and reconciles before returning.
"""
import sys
from runner import run_case

mode, tag = sys.argv[1], sys.argv[2]
if mode == "ladder":
    run_case(f"{tag}-warmup", vus=50, duration_s=20, stock=600, drain_timeout=900,
             meta={"scenario": "A-warmup"})
    for vus, dur, reps in [(10, 30, 1), (25, 30, 1), (50, 30, 2), (100, 30, 3),
                           (200, 30, 2), (300, 20, 1), (500, 20, 1), (1000, 20, 1)]:
        for i in range(1, reps + 1):
            run_case(f"{tag}A-{vus}vu-r{i}", vus=vus, duration_s=dur, stock=400000,
                     drain_timeout=1800, meta={"scenario": "A"})
elif mode == "scarce":
    run_case(f"{tag}B-1000grab100", vus=1000, iterations=1, stock=100,
             drain_timeout=900, meta={"scenario": "B"})
    run_case(f"{tag}B-10000grab1000", vus=2500, iterations=4, stock=1000,
             drain_timeout=900, meta={"scenario": "B"})
elif mode == "bucket-a":
    buckets = int(tag)
    run_case(f"b{buckets}-warmup", vus=50, duration_s=15, stock=300, drain_timeout=300,
             buckets=buckets, meta={"scenario": "warmup", "buckets": buckets})
    for i in (1, 2):
        run_case(f"b{buckets}A-100vu-r{i}", vus=100, duration_s=30, stock=400000,
                 drain_timeout=900, buckets=buckets, meta={"scenario": "A", "buckets": buckets})
    run_case(f"b{buckets}B-10000grab1000", vus=2500, iterations=4, stock=1000,
             drain_timeout=900, buckets=buckets, meta={"scenario": "B", "buckets": buckets})
else:
    raise SystemExit(f"unknown mode {mode}")
print("SCENARIO_DONE", mode, tag)
