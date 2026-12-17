"""Orchestrate one benchmark run: activity -> sampler + k6 -> drain -> reconcile -> result JSON."""
import os, sys, time, json, subprocess, hashlib
import benchlib as B

BENCH = B.BENCH
RESULTS = os.path.join(BENCH, "results")
os.makedirs(RESULTS, exist_ok=True)
USERS_CSV = os.environ.get("BENCH_USERS_CSV", os.path.join(BENCH, "data", "users.csv"))
SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
K6_BIN = os.environ.get("K6_BIN", "k6")

def mysql_status(cur):
    cur.execute("SHOW GLOBAL STATUS WHERE Variable_name IN ('Questions','Innodb_row_lock_waits','Innodb_row_lock_time','Innodb_row_lock_current_waits','Threads_running','Threads_connected','Created_tmp_disk_tables','Slow_queries','Com_commit','Com_rollback')")
    return {r["Variable_name"]: int(r["Value"]) for r in cur.fetchall()}

def redis_snapshot(r):
    info = r.info()
    cmdstats = r.info("commandstats")
    return {
        "used_memory": info.get("used_memory"), "total_commands_processed": info.get("total_commands_processed"),
        "used_cpu_sys": info.get("used_cpu_sys"), "used_cpu_user": info.get("used_cpu_user"),
        "keyspace_hits": info.get("keyspace_hits"), "keyspace_misses": info.get("keyspace_misses"),
        "evalsha": cmdstats.get("cmdstat_evalsha"), "eval": cmdstats.get("cmdstat_eval"),
        "hgetall": cmdstats.get("cmdstat_hgetall"), "expire": cmdstats.get("cmdstat_expire"),
    }

def run_case(name, *, vus, duration_s=None, iterations=0, stock, batches=1, per_user_limit=1,
             quantity=1, buckets=4, user_offset=0, warmup_s=0, drain_timeout=1800, meta=None):
    owner_token, _ = B.ensure_store_and_owner()
    med = B.ensure_medicine(owner_token)
    run_tag = hashlib.md5(name.encode()).hexdigest()[:8]
    result = {"name": name, "vus": vus, "duration_s": duration_s, "iterations": iterations,
              "stock": stock, "batches": batches, "per_user_limit": per_user_limit, "quantity": quantity,
              "buckets": buckets, "meta": meta or {}, "started_at": time.strftime("%Y-%m-%dT%H:%M:%S%z")}
    conn = B.db(); cur = conn.cursor(); r = B.rds()

    def do_load(activity_id, vus_, dur_, iters_, offset_, tag_suffix, sample=False):
        summary_path = os.path.join(RESULTS, f"{name}{tag_suffix}-k6.json")
        env = dict(os.environ, ACTIVITY_ID=str(activity_id), USERS_CSV=USERS_CSV, VUS=str(vus_),
                   USER_OFFSET=str(offset_), RUN_TAG=run_tag, QUANTITY=str(quantity),
                   SUMMARY_PATH=summary_path)
        if iters_: env["ITERATIONS"] = str(iters_)
        else: env["DURATION"] = f"{dur_}s"
        sampler = None
        if sample:
            sample_path = os.path.join(RESULTS, f"{name}-samples.jsonl")
            sampler = subprocess.Popen([sys.executable, os.path.join(SCRIPT_DIR, "sampler.py"),
                                        str(activity_id), sample_path, str((dur_ or 120) + drain_timeout)],
                                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            result["samples_file"] = sample_path
        t0 = time.time()
        proc = subprocess.run([K6_BIN, "run", os.path.join(SCRIPT_DIR, "k6_reserve.js")],
                              env=env, capture_output=True, text=True, timeout=3600)
        elapsed = time.time() - t0
        with open(summary_path) as f: summary = json.load(f)
        return elapsed, summary, proc.stdout[-500:], sampler

    # warmup on separate activity (sacrificial), then wait its drain to not pollute formal run
    if warmup_s:
        w_act = B.create_activity(owner_token, med, quantity=200000, per_user_limit=per_user_limit,
                                  batches=batches, start_delay_s=12, title=f"warmup-{name}")
        result["warmup_activity"] = w_act
        el, summ, _, _ = do_load(w_act, vus, warmup_s, 0, user_offset, "-warmup")
        result["warmup"] = {"elapsed": el, "accepted": summ.get("biz_accepted", {}).get("count", 0),
                            "requests": summ.get("http_reqs", {}).get("count", 0)}
        drain_el, counts = B.wait_terminal(w_act, timeout_s=drain_timeout)
        result["warmup_drain_s"] = drain_el
        print(f"[{name}] warmup accepted={result['warmup']['accepted']} drain={drain_el:.0f}s", flush=True)

    activity_id = B.create_activity(owner_token, med, quantity=stock, per_user_limit=per_user_limit,
                                    batches=batches, start_delay_s=12, title=name)
    result["activity_id"] = activity_id
    result["mysql_before"] = mysql_status(cur)
    result["redis_before"] = redis_snapshot(r)
    t_start = time.time()
    elapsed, summary, tail, sampler = do_load(activity_id, vus, duration_s, iterations, user_offset, "", sample=True)
    result["load_elapsed_s"] = elapsed
    result["k6"] = summary
    result["counts_at_load_end"] = {f"{k[0]}|{k[1]}": v for k, v in B.request_status_counts(activity_id).items()}
    print(f"[{name}] load done {elapsed:.1f}s req={summary.get('http_reqs',{}).get('count')} "
          f"accepted={summary.get('biz_accepted',{}).get('count')} soldout={summary.get('biz_sold_out',{}).get('count')}", flush=True)
    drain_el, counts = B.wait_terminal(activity_id, timeout_s=drain_timeout)
    result["drain_s"] = drain_el
    # Eventual Redis/DB stock alignment via drift job (15s cycle): poll briefly.
    align_t0 = time.time()
    while time.time() - align_t0 < 25:
        rec_tmp = B.reconcile(activity_id, buckets=buckets)
        if rec_tmp["checks"]["redis_mirror_eq_db"] and rec_tmp["checks"]["redis_buckets_eq_db"] is not False:
            break
        time.sleep(2)
    result["alignment_wait_s"] = round(time.time() - align_t0, 1)
    result["total_s"] = time.time() - t_start
    if sampler: sampler.terminate()
    result["counts_final"] = {f"{k[0]}|{k[1]}": v for k, v in counts.items()}
    result["mysql_after"] = mysql_status(cur)
    result["redis_after"] = redis_snapshot(r)
    result["reconcile"] = B.reconcile(activity_id, buckets=buckets)
    # derived
    req = summary.get("http_reqs", {}).get("count", 0)
    acc = summary.get("biz_accepted", {}).get("count", 0)
    orders = result["reconcile"]["orders"]["c"]
    result["derived"] = {
        "http_qps": req / elapsed if elapsed else 0,
        "accepted_tps": acc / elapsed if elapsed else 0,
        "orders": orders,
        "order_tps_overall": orders / result["total_s"] if result["total_s"] else 0,
    }
    with open(os.path.join(RESULTS, f"{name}.json"), "w") as f:
        json.dump(result, f, ensure_ascii=False, indent=1, default=str)
    print(f"[{name}] drain={drain_el:.0f}s orders={orders} checks={result['reconcile']['checks']}", flush=True)
    conn.close()
    return result

if __name__ == "__main__":
    print("import run_case from runner")
