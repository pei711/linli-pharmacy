"""1s sampler: process CPU/RSS, DB progress counts, MySQL/Redis status. Writes JSONL."""
import os, sys, time, json
import benchlib as B

def proc_stat(pid):
    try:
        with open(f"/proc/{pid}/stat") as f: parts = f.read().rsplit(") ", 1)[1].split()
        utime, stime = int(parts[11]), int(parts[12])
        with open(f"/proc/{pid}/status") as f:
            rss = [l for l in f if l.startswith("VmRSS")][0].split()[1]
        return {"cpu_ticks": utime + stime, "rss_kb": int(rss)}
    except Exception:
        return None

def find_pid(pattern):
    for pid in os.listdir("/proc"):
        if not pid.isdigit(): continue
        try:
            with open(f"/proc/{pid}/cmdline", "rb") as f: cmd = f.read().decode(errors="ignore")
            if pattern in cmd: return int(pid)
        except Exception: pass
    return None

def main():
    activity_id = int(sys.argv[1]); out_path = sys.argv[2]; duration = float(sys.argv[3])
    pids = {
        "app": find_pid("AI-dianping-backend-0.0.1-SNAPSHOT.jar"),
        "mysql": find_pid("mysqld"),
        "redis": find_pid("redis-server"),
        "kafka": find_pid("kafka.Kafka"),
        "k6": find_pid("k6 run"),
    }
    conn = B.db(); cur = conn.cursor(); r = B.rds()
    t0 = time.time(); prev_cpu = None
    with open(out_path, "w") as out:
        while time.time() - t0 < duration:
            now = time.time()
            row = {"t": round(now - t0, 2), "ts": now}
            # system cpu
            with open("/proc/stat") as f: cpu = [int(x) for x in f.readline().split()[1:]]
            if prev_cpu:
                tot = sum(cpu) - sum(prev_cpu); idle = cpu[3] - prev_cpu[3]
                row["sys_cpu_pct"] = round(100 * (1 - idle / tot), 1) if tot else 0
            prev_cpu = cpu
            for name, pid in pids.items():
                if pid: row[name] = proc_stat(pid)
            try:
                cur.execute("SELECT status, COUNT(*) c FROM seckill_request WHERE activity_id=%s GROUP BY status", (activity_id,))
                row["req"] = {x["status"]: x["c"] for x in cur.fetchall()}
                cur.execute("SELECT COUNT(*) c FROM pharmacy_order WHERE activity_id=%s", (activity_id,))
                row["orders"] = cur.fetchone()["c"]
                cur.execute("SELECT COUNT(*) c FROM outbox_event WHERE status IN ('PENDING','CLAIMED')")
                row["outbox_pending"] = cur.fetchone()["c"]
            except Exception as e:
                row["db_err"] = str(e)[:100]
            try:
                info = r.info("stats"); row["redis_ops"] = info.get("instantaneous_ops_per_sec")
                row["redis_cmds"] = info.get("total_commands_processed")
            except Exception: pass
            out.write(json.dumps(row) + "\n"); out.flush()
            time.sleep(max(0, 1.0 - (time.time() - now)))
    conn.close()

if __name__ == "__main__":
    main()
