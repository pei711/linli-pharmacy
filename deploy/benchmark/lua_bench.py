"""Redis Lua-layer benchmark for reserve.lua: single key vs 4/8/16 buckets.
Raw RESP pipelining client. Scenarios: ample / tail / skew / partial-empty /
fragmented-qty / release-retry. Writes JSON results."""
import os, sys, time, json, socket, threading, statistics
import benchlib as B

LUA_PATH = os.path.join(B.BENCH, "repo/AI-dianping-backend/src/main/resources/pharmacy/reserve.lua")
INIT_PATH = os.path.join(B.BENCH, "repo/AI-dianping-backend/src/main/resources/pharmacy/activity-init.lua")
RELEASE_PATH = os.path.join(B.BENCH, "repo/AI-dianping-backend/src/main/resources/pharmacy/release-reservation.lua")
RESULTS = os.path.join(B.BENCH, "results")

def resp_cmd(*args):
    out = [f"*{len(args)}\r\n".encode()]
    for a in args:
        b = str(a).encode()
        out.append(f"${len(b)}\r\n".encode() + b + b"\r\n")
    return b"".join(out)

class RespClient:
    def __init__(self):
        self.sock = socket.create_connection(("127.0.0.1", 16379))
        self.buf = b""
    def _readline(self):
        while b"\r\n" not in self.buf:
            chunk = self.sock.recv(65536)
            if not chunk: raise ConnectionError("closed")
            self.buf += chunk
        line, self.buf = self.buf.split(b"\r\n", 1)
        return line
    def read_reply(self):
        line = self._readline()
        t, rest = chr(line[0]), line[1:]
        if t == ":": return int(rest)
        if t == "+": return rest.decode()
        if t == "-": return ("ERR", rest.decode())
        if t == "$":
            n = int(rest)
            if n == -1: return None
            while len(self.buf) < n + 2:
                self.buf += self.sock.recv(65536)
            data, self.buf = self.buf[:n], self.buf[n+2:]
            return data.decode()
        if t == "*":
            return [self.read_reply() for _ in range(int(rest))]
        raise ValueError(line)
    def pipeline(self, cmds):
        self.sock.sendall(b"".join(cmds))
        return [self.read_reply() for _ in cmds]

def bucket_hash(user_id, buckets):
    h = 0
    for ch in str(user_id):
        h = (h * 31 + ord(ch)) % 2147483647
    return h % buckets

def setup_activity(r, activity_id, stock, buckets, per_user_limit=1, bucket_preset=None):
    # clean keys
    keys = [f"pharmacy:seckill:stock:{activity_id}", f"pharmacy:seckill:status:{activity_id}",
            f"pharmacy:seckill:activity:{activity_id}", f"pharmacy:seckill:user:{activity_id}",
            f"pharmacy:seckill:pending:{activity_id}"]
    keys += [f"pharmacy:seckill:stock:{activity_id}:b:{i}" for i in range(16)]
    r.delete(*keys)
    now = int(time.time())
    init_keys = keys[:3] + ([f"pharmacy:seckill:stock:{activity_id}:b:{i}" for i in range(buckets)] if buckets > 1 else [])
    with open(INIT_PATH) as f: init_lua = f.read()
    code = r.eval(init_lua, len(init_keys), *init_keys, stock, now - 60, now + 86400, 1, 1, 90000, per_user_limit)
    assert code == 1, code
    if bucket_preset is not None:
        for i, v in enumerate(bucket_preset):
            r.set(f"pharmacy:seckill:stock:{activity_id}:b:{i}", v)
        r.set(f"pharmacy:seckill:stock:{activity_id}", sum(bucket_preset))

def reserve_cmd(sha, activity_id, buckets, request_id, user_id, quantity=1):
    now = int(time.time())
    keys = [f"pharmacy:seckill:stock:{activity_id}", f"pharmacy:seckill:status:{activity_id}",
            f"pharmacy:seckill:activity:{activity_id}", f"pharmacy:seckill:user:{activity_id}",
            f"pharmacy:seckill:reservation:{request_id}", f"pharmacy:seckill:pending:{activity_id}",
            f"pharmacy:seckill:rate:activity:{activity_id}:{now}",
            f"pharmacy:seckill:rate:ip:bench:{now}",
            f"pharmacy:seckill:rate:user:{activity_id}:{user_id}:{now}"]
    if buckets > 1:
        keys += [f"pharmacy:seckill:stock:{activity_id}:b:{i}" for i in range(buckets)]
    args = [request_id, str(user_id), quantity, now, now + 3600, activity_id, 2, 100000000, 100000000, 100000000, 604800]
    return resp_cmd("EVALSHA", sha, len(keys), *keys, *args)

def run_load(activity_id, buckets, user_ids, quantity=1, conns=10, pipeline_depth=50, tag="x"):
    with open(LUA_PATH) as f: sha = B.rds().script_load(f.read())
    chunks = [user_ids[i::conns] for i in range(conns)]
    results = [None] * conns
    def worker(idx, users):
        client = RespClient()
        codes = {}
        lat = []
        t0 = time.time()
        for j in range(0, len(users), pipeline_depth):
            batch = users[j:j+pipeline_depth]
            cmds = [reserve_cmd(sha, activity_id, buckets, f"lua-{tag}-{idx}-{j+k}", uid, quantity)
                    for k, uid in enumerate(batch)]
            bt = time.time()
            replies = client.pipeline(cmds)
            bt = (time.time() - bt) * 1000 / len(batch)
            lat.append(bt)
            for rep in replies:
                codes[rep] = codes.get(rep, 0) + 1
        results[idx] = {"codes": codes, "elapsed": time.time() - t0, "batch_lat_ms": lat}
        client.sock.close()
    threads = [threading.Thread(target=worker, args=(i, chunks[i])) for i in range(conns)]
    t0 = time.time()
    for t in threads: t.start()
    for t in threads: t.join()
    elapsed = time.time() - t0
    codes = {}
    for res in results:
        for k, v in res["codes"].items(): codes[k] = codes.get(k, 0) + v
    return {"elapsed_s": elapsed, "qps": len(user_ids) / elapsed, "codes": {str(k): v for k, v in codes.items()}}

def final_stock(r, activity_id, buckets):
    mirror = int(r.get(f"pharmacy:seckill:stock:{activity_id}") or 0)
    bucket_vals = [int(r.get(f"pharmacy:seckill:stock:{activity_id}:b:{i}") or 0) for i in range(buckets)] if buckets > 1 else []
    return mirror, bucket_vals

def scenario(name, buckets, stock, user_ids, quantity=1, per_user_limit=1, bucket_preset=None,
             conns=10, pipeline_depth=50, activity_id=990001):
    r = B.rds()
    setup_activity(r, activity_id, stock, buckets, per_user_limit, bucket_preset)
    info0 = r.info(); cs0 = r.info("commandstats").get("cmdstat_evalsha", {})
    out = run_load(activity_id, buckets, user_ids, quantity, conns, pipeline_depth, tag=name)
    info1 = r.info(); cs1 = r.info("commandstats").get("cmdstat_evalsha", {})
    mirror, bucket_vals = final_stock(r, activity_id, buckets)
    accepted = out["codes"].get("0", 0)
    out.update({
        "name": name, "buckets": buckets, "stock": stock, "requests": len(user_ids), "quantity": quantity,
        "accepted": accepted, "mirror": mirror, "bucket_vals": bucket_vals,
        "bucket_sum": sum(bucket_vals) if bucket_vals else None,
        "redis_cpu_s": round((info1["used_cpu_user"] + info1["used_cpu_sys"]) - (info0["used_cpu_user"] + info0["used_cpu_sys"]), 3),
        "evalsha_calls": cs1.get("calls", 0) - cs0.get("calls", 0),
        "evalsha_usec_per_call": round((cs1.get("usec", 0) - cs0.get("usec", 0)) / max(1, cs1.get("calls", 0) - cs0.get("calls", 0)), 2),
        "oversell": max(0, accepted * quantity - stock),
        "undersell": max(0, stock - accepted * quantity) if len(user_ids) * quantity >= stock else 0,
    })
    print(f"{name} buckets={buckets}: qps={out['qps']:.0f} accepted={accepted} codes={out['codes']} "
          f"mirror={mirror} buckets_sum={out['bucket_sum']} lua_us={out['evalsha_usec_per_call']}", flush=True)
    return out

def main():
    all_out = []
    N = 60000
    users = list(range(2000000, 2000000 + N))
    for buckets in [1, 4, 8, 16]:
        # ample stock, throughput (pipelined)
        all_out.append(scenario(f"lua-ample-b{buckets}", buckets, 10_000_000, users, conns=10, pipeline_depth=50))
        # ample stock, latency-oriented (no pipeline, 20 conns, fewer req)
        all_out.append(scenario(f"lua-ample-lat-b{buckets}", buckets, 10_000_000, users[:20000], conns=20, pipeline_depth=1))
        # tail contention: 20000 grab 1000
        all_out.append(scenario(f"lua-tail-b{buckets}", buckets, 1000, users[:20000], conns=20, pipeline_depth=20))
    # skew: userIds crafted to hash to bucket 0 start (for buckets>1); same set for single key
    for buckets in [1, 4, 8, 16]:
        if buckets == 1:
            skew_users = users[:20000]
        else:
            skew_users = []
            uid = 3000000
            while len(skew_users) < 20000:
                if bucket_hash(uid, buckets) == 0: skew_users.append(uid)
                uid += 1
        all_out.append(scenario(f"lua-skew-b{buckets}", buckets, 10_000_000, skew_users, conns=10, pipeline_depth=50))
    # partial buckets empty: half buckets 0, rest hold stock; ample total
    for buckets in [4, 8, 16]:
        preset = [0] * (buckets // 2) + [2_000_000] * (buckets - buckets // 2)
        all_out.append(scenario(f"lua-partial-empty-b{buckets}", buckets, sum(preset), users[:30000],
                                bucket_preset=preset, conns=10, pipeline_depth=50))
    # fragmented quantity=5: each bucket holds 4 (<5) but total ample -> bucket mode must reject all (少卖)
    for buckets in [1, 4, 8, 16]:
        if buckets == 1:
            all_out.append(scenario("lua-frag-q5-b1", 1, 4, users[:100], quantity=5, per_user_limit=5, conns=5, pipeline_depth=10))
        else:
            preset = [4] * buckets
            all_out.append(scenario(f"lua-frag-q5-b{buckets}", buckets, sum(preset), users[:100], quantity=5,
                                    per_user_limit=5, bucket_preset=preset, conns=5, pipeline_depth=10))
    with open(os.path.join(RESULTS, "lua-layer.json"), "w") as f:
        json.dump(all_out, f, ensure_ascii=False, indent=1)
    print("LUA_LAYER_DONE")

if __name__ == "__main__":
    main()
