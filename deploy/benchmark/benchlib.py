"""Shared benchmark helpers: DB/Redis/API access, seeding, activity creation, reconcile."""
import os, time, uuid, json
import requests
import pymysql
import redis as redis_lib

BENCH = os.environ.get("BENCH_DIR", os.path.dirname(os.path.abspath(__file__)))
APP = os.environ.get("BENCH_APP_URL", "http://127.0.0.1:18081")
DB_PASS = os.environ.get("BENCH_DB_PASSWORD", "benchpass_local_only")  # synthetic local-only credential

def db():
    return pymysql.connect(host=os.environ.get("BENCH_DB_HOST","127.0.0.1"), port=int(os.environ.get("BENCH_DB_PORT","13306")), user=os.environ.get("BENCH_DB_USER","bench"), password=DB_PASS,
                           database=os.environ.get("BENCH_DB_NAME","hmdp_bench"), autocommit=True, cursorclass=pymysql.cursors.DictCursor)

def rds():
    return redis_lib.Redis(host=os.environ.get("BENCH_REDIS_HOST","127.0.0.1"), port=int(os.environ.get("BENCH_REDIS_PORT","16379")), decode_responses=True)

def api(method, path, token=None, body=None, headers=None, timeout=30):
    h = {"Content-Type": "application/json"}
    if token: h["authorization"] = token
    if headers: h.update(headers)
    r = requests.request(method, APP + path, json=body, headers=h, timeout=timeout)
    try: return r.status_code, r.json()
    except Exception: return r.status_code, {"raw": r.text[:500]}

def login_route_a(phone):
    s, b = api("POST", f"/user/code?phone={phone}")
    code = b["data"]["code"]
    s, b = api("POST", "/user/login", body={"phone": phone, "code": code})
    return b["data"]

OWNER_PHONE = "19900000001"
STORE_ID = 900010

def ensure_store_and_owner():
    """Seed shop + owner user + ownership; return owner token (route A login)."""
    conn = db(); cur = conn.cursor()
    cur.execute("SELECT id FROM tb_shop WHERE id=%s", (STORE_ID,))
    if not cur.fetchone():
        cur.execute("""INSERT INTO tb_shop (id,name,type_id,images,area,address,x,y,avg_price,sold,comments,score,open_hours)
                       VALUES (%s,'压测药房',1,'','压测区','压测路1号',118.1,24.5,100,0,0,45,'00:00-23:59')""", (STORE_ID,))
    token = login_route_a(OWNER_PHONE)
    s, me = api("GET", "/user/me", token=token)
    owner_id = me["data"]["id"]
    cur.execute("INSERT INTO tb_shop_owner (shop_id,user_id) VALUES (%s,%s) ON DUPLICATE KEY UPDATE user_id=VALUES(user_id)",
                (STORE_ID, owner_id))
    conn.close()
    return token, owner_id

def ensure_medicine(owner_token, name="压测药品"):
    conn = db(); cur = conn.cursor()
    cur.execute("SELECT id FROM pharmacy_medicine WHERE store_id=%s AND name=%s", (STORE_ID, name))
    row = cur.fetchone()
    conn.close()
    if row: return row["id"]
    s, b = api("POST", "/api/v1/admin/medicines", token=owner_token,
               body={"storeId": STORE_ID, "name": name, "specification": "10片/盒", "saleCategory": "OTC"})
    assert b.get("success"), b
    return b["data"]

_batch_seq = [0]
def create_activity(owner_token, medicine_id, quantity, per_user_limit=1, batches=1,
                    start_delay_s=15, duration_s=7200, title="压测活动"):
    """Add fresh inventory batch(es), create+publish activity, wait until start. Returns activity_id."""
    per_batch = quantity // batches
    assert per_batch * batches == quantity, "quantity must divide by batches"
    for i in range(batches):
        _batch_seq[0] += 1
        s, b = api("POST", "/api/v1/admin/inventory/batches", token=owner_token, body={
            "storeId": STORE_ID, "medicineId": medicine_id,
            "batchNo": f"BENCH-{int(time.time())}-{_batch_seq[0]}",
            "productionDate": "2026-12-01", "expireDate": "2028-06-01", "quantity": per_batch})
        assert b.get("success"), b
    now = time.time()
    # app interprets LocalDateTime in Asia/Shanghai; VM clock is UTC
    fmt = lambda t: time.strftime("%Y-%m-%dT%H:%M:%S", time.gmtime(t + 8 * 3600))
    s, b = api("POST", "/api/v1/admin/activities", token=owner_token, body={
        "storeId": STORE_ID, "medicineId": medicine_id, "title": title, "quantity": quantity,
        "perUserLimit": per_user_limit, "startAt": fmt(now + start_delay_s), "endAt": fmt(now + start_delay_s + duration_s)})
    assert b.get("success"), b
    activity_id = b["data"]
    s, b = api("POST", f"/api/v1/admin/activities/{activity_id}/publish", token=owner_token)
    assert b.get("success"), b
    wait = now + start_delay_s - time.time() + 0.5
    if wait > 0: time.sleep(wait)
    return activity_id

def seed_users(count, start_index=0, phone_prefix="1991"):
    """Route B bulk synthetic users: tb_user rows + Redis login token hashes (same shape as login-issued).
    Returns list of (user_id, token). Idempotent by phone."""
    conn = db(); cur = conn.cursor()
    phones = [f"{phone_prefix}{start_index + i:07d}" for i in range(count)]
    # multi-row insert in chunks (autocommit per chunk, not per row)
    for j in range(0, count, 2000):
        chunk = phones[j:j+2000]
        vals = ",".join(cur.mogrify("(%s,%s,'')", (p, f"load_{start_index+j+k}")) for k, p in enumerate(chunk))
        cur.execute(f"INSERT IGNORE INTO tb_user (phone,nick_name,icon) VALUES {vals}")
    id_by_phone = {}
    for j in range(0, count, 5000):
        chunk = phones[j:j+5000]
        cur.execute(f"SELECT id,phone FROM tb_user WHERE phone IN ({','.join(['%s']*len(chunk))})", chunk)
        id_by_phone.update({r["phone"]: r["id"] for r in cur.fetchall()})
    conn.close()
    r = rds(); pipe = r.pipeline()
    users = []
    for i, p in enumerate(phones):
        uid = id_by_phone[p]
        token = uuid.uuid4().hex
        pipe.hset(f"login:token:{token}", mapping={"id": uid, "nickName": f"load_{start_index+i}", "icon": ""})
        pipe.expire(f"login:token:{token}", 86400)
        users.append((uid, token))
        if i % 2000 == 1999: pipe.execute(); pipe = r.pipeline()
    pipe.execute()
    return users

def write_users_csv(users, path):
    with open(path, "w") as f:
        f.write("user_id,token\n")
        for uid, token in users:
            f.write(f"{uid},{token}\n")

def reserve(token, activity_id, quantity=1, idem=None):
    return api("POST", f"/api/v1/activities/{activity_id}/reserve", token=token,
               body={"quantity": quantity},
               headers={"Idempotency-Key": idem or str(uuid.uuid4())})

def request_status_counts(activity_id):
    conn = db(); cur = conn.cursor()
    cur.execute("SELECT status, failure_code, COUNT(*) c FROM seckill_request WHERE activity_id=%s GROUP BY status, failure_code",
                (activity_id,))
    rows = cur.fetchall(); conn.close()
    return {(r["status"], r["failure_code"]): r["c"] for r in rows}

def wait_terminal(activity_id, timeout_s=1800, poll_s=2):
    """Wait until no INITIALIZING/PROCESSING for activity; return (elapsed, counts)."""
    t0 = time.time()
    while True:
        counts = request_status_counts(activity_id)
        pending = sum(c for (st, _), c in counts.items() if st in ("INITIALIZING", "PROCESSING"))
        if pending == 0:
            return time.time() - t0, counts
        if time.time() - t0 > timeout_s:
            return time.time() - t0, counts
        time.sleep(poll_s)

def reconcile(activity_id, buckets, expected_requests=None):
    """Full correctness assertions for one activity. Returns dict of checks."""
    conn = db(); cur = conn.cursor(); r = rds()
    q = lambda sql, *a: (cur.execute(sql, a), cur.fetchall())[1]
    act = q("SELECT total_qty, remaining_qty, per_user_limit FROM seckill_activity WHERE id=%s", activity_id)[0]
    orders = q("SELECT COUNT(*) c, COALESCE(SUM(quantity),0) qty, COUNT(DISTINCT user_id) users, COUNT(DISTINCT request_id) reqs FROM pharmacy_order WHERE activity_id=%s", activity_id)[0]
    reqs = q("SELECT status, COUNT(*) c, COALESCE(SUM(quantity),0) qty FROM seckill_request WHERE activity_id=%s GROUP BY status", activity_id)
    by_status = {x["status"]: x for x in reqs}
    batch_sum = q("SELECT COALESCE(SUM(remaining_qty),0) s, COALESCE(SUM(reserved_qty),0) r, MIN(remaining_qty) mn FROM seckill_activity_batch WHERE activity_id=%s", activity_id)[0]
    dup_user = q("SELECT COUNT(*) c FROM (SELECT user_id FROM pharmacy_order WHERE activity_id=%s GROUP BY user_id HAVING COUNT(*)>1) t", activity_id)[0]["c"]
    neg = q("SELECT COUNT(*) c FROM inventory_batch WHERE store_id=%s AND (available_qty<0 OR activity_reserved_qty<0 OR order_reserved_qty<0 OR on_hand_qty<0)", STORE_ID)[0]["c"]
    outbox_pending = q("SELECT COUNT(*) c FROM outbox_event WHERE status IN ('PENDING','CLAIMED')")[0]["c"]
    fefo_bad = q("""SELECT COUNT(*) c FROM order_batch_reservation obr
                    JOIN pharmacy_order o ON o.order_no=obr.order_no
                    JOIN inventory_batch ib ON ib.id=obr.batch_id
                    JOIN seckill_activity_batch ab ON ab.activity_id=o.activity_id AND ab.batch_id=obr.batch_id
                    WHERE o.activity_id=%s AND ib.expire_date < (SELECT DATE_ADD(end_at, INTERVAL 2 DAY) FROM seckill_activity WHERE id=%s)""",
                 activity_id, activity_id)[0]["c"]
    conn.close()
    mirror = r.get(f"pharmacy:seckill:stock:{activity_id}")
    bucket_vals = []
    if buckets > 1:
        bucket_vals = [int(r.get(f"pharmacy:seckill:stock:{activity_id}:b:{i}") or 0) for i in range(buckets)]
    success_qty = by_status.get("SUCCESS", {}).get("qty", 0)
    checks = {
        "activity": act, "orders": orders, "by_status": {k: {"c": v["c"], "qty": v["qty"]} for k, v in by_status.items()},
        "batch_remaining_sum": batch_sum["s"], "batch_reserved_sum": batch_sum["r"],
        "redis_mirror": int(mirror) if mirror is not None else None,
        "redis_buckets": bucket_vals, "redis_bucket_sum": sum(bucket_vals) if bucket_vals else None,
        "checks": {
            "orders_not_exceed_stock": orders["qty"] <= act["total_qty"],
            "one_order_per_user": dup_user == 0,
            "no_duplicate_orders": orders["c"] == orders["reqs"],
            "no_negative_inventory": neg == 0 and batch_sum["mn"] >= 0,
            "db_remaining_eq_batch_sum": act["remaining_qty"] == batch_sum["s"],
            "db_remaining_eq_total_minus_success": act["remaining_qty"] == act["total_qty"] - success_qty,
            "redis_mirror_eq_db": (int(mirror) if mirror is not None else None) == act["remaining_qty"],
            "redis_buckets_eq_db": (sum(bucket_vals) == act["remaining_qty"]) if bucket_vals else None,
            "no_pending_requests": all(s not in by_status for s in ("INITIALIZING", "PROCESSING")),
            "outbox_drained": outbox_pending == 0,
            "fefo_expiry_ok": fefo_bad == 0,
        },
    }
    if expected_requests is not None:
        checks["checks"]["request_count_eq_expected"] = sum(v["c"] for v in by_status.values()) == expected_requests
    return checks
