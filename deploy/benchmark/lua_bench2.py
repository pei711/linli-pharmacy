"""Lua layer v2: repeats with median, fair fragmentation, release-retry, duplicate."""
import os, json, statistics, time
import benchlib as B
from lua_bench import scenario, setup_activity, reserve_cmd, RespClient, bucket_hash, final_stock, LUA_PATH, RELEASE_PATH

RESULTS = os.path.join(B.BENCH, "results")
out = []
users = list(range(2000000, 2060000))

def med_scenario(name, buckets, stock, user_ids, reps=3, **kw):
    runs = [scenario(f"{name}-r{i+1}", buckets, stock, user_ids, **kw) for i in range(reps)]
    med = dict(runs[0])
    med["name"] = name
    med["qps_runs"] = [round(r["qps"]) for r in runs]
    med["qps"] = statistics.median(r["qps"] for r in runs)
    med["lua_us_runs"] = [r["evalsha_usec_per_call"] for r in runs]
    med["evalsha_usec_per_call"] = statistics.median(r["evalsha_usec_per_call"] for r in runs)
    print(f"MEDIAN {name}: qps={med['qps']:.0f} runs={med['qps_runs']} lua_us={med['evalsha_usec_per_call']}", flush=True)
    out.append(med)
    return med

for buckets in [1, 4, 8, 16]:
    med_scenario(f"lua2-ample-b{buckets}", buckets, 10_000_000, users, conns=20, pipeline_depth=100)
for buckets in [1, 4, 8, 16]:
    med_scenario(f"lua2-tail-b{buckets}", buckets, 1000, users[:20000], conns=20, pipeline_depth=50)
# fair fragmentation: total stock 6400, quantity 5; buckets preset fragmented 4-per-bucket pattern scaled:
# b1: 6400 in one key -> accepts 1280. bN: preset each bucket = 6400/N but with remainder pattern making
# many buckets hold 4 mod 5 residue; simplest: preset buckets to 4 each and put rest in bucket0.
for buckets in [1, 4, 8, 16]:
    if buckets == 1:
        out.append(scenario("lua2-fragfair-b1", 1, 6400, users[:2000], quantity=5, per_user_limit=5, conns=10, pipeline_depth=50))
    else:
        preset = [4] * buckets
        preset[0] = 6400 - 4 * (buckets - 1)
        out.append(scenario(f"lua2-fragfair-b{buckets}", buckets, 6400, users[:2000], quantity=5,
                            per_user_limit=5, bucket_preset=preset, conns=10, pipeline_depth=50))
# extreme fragmentation: every bucket holds 4, total 4*N, quantity 5 -> zero accepts despite total>=5 for N>=2
for buckets in [4, 8, 16]:
    preset = [4] * buckets
    out.append(scenario(f"lua2-fragextreme-b{buckets}", buckets, sum(preset), users[:200], quantity=5,
                        per_user_limit=5, bucket_preset=preset, conns=5, pipeline_depth=20))

# release + re-reserve correctness (buckets 1 and 4): reserve 100, release all, re-reserve same users
r = B.rds()
with open(LUA_PATH) as f: reserve_sha = r.script_load(f.read())
with open(RELEASE_PATH) as f: release_sha = r.script_load(f.read())
for buckets in [1, 4]:
    act = 990002
    setup_activity(r, act, 100, buckets)
    client = RespClient()
    cmds = [reserve_cmd(reserve_sha, act, buckets, f"rel-{buckets}-{i}", 4000000 + i) for i in range(100)]
    replies = client.pipeline(cmds)
    assert all(x == 0 for x in replies), replies[:5]
    mirror1, bv1 = final_stock(r, act, buckets)
    # release each
    from lua_bench import resp_cmd
    rel_cmds = []
    for i in range(100):
        rid = f"rel-{buckets}-{i}"
        keys = [f"pharmacy:seckill:stock:{act}", f"pharmacy:seckill:status:{act}",
                f"pharmacy:seckill:activity:{act}", f"pharmacy:seckill:user:{act}",
                f"pharmacy:seckill:reservation:{rid}", f"pharmacy:seckill:pending:{act}"]
        if buckets > 1: keys += [f"pharmacy:seckill:stock:{act}:b:{j}" for j in range(buckets)]
        rel_cmds.append(resp_cmd("EVALSHA", release_sha, len(keys), *keys, rid, str(4000000 + i)))
    replies = client.pipeline(rel_cmds)
    mirror2, bv2 = final_stock(r, act, buckets)
    # re-reserve same users, new request ids
    cmds = [reserve_cmd(reserve_sha, act, buckets, f"rel2-{buckets}-{i}", 4000000 + i) for i in range(100)]
    replies2 = client.pipeline(cmds)
    mirror3, bv3 = final_stock(r, act, buckets)
    rec = {"name": f"lua2-release-retry-b{buckets}", "buckets": buckets,
           "after_reserve_mirror": mirror1, "after_release_mirror": mirror2, "after_release_buckets": bv2,
           "re_reserve_accepted": sum(1 for x in replies2 if x == 0), "final_mirror": mirror3, "final_buckets": bv3}
    print(rec, flush=True)
    out.append(rec)
    client.sock.close()

with open(os.path.join(RESULTS, "lua-layer-v2.json"), "w") as f:
    json.dump(out, f, ensure_ascii=False, indent=1, default=str)
print("LUA_V2_DONE")
