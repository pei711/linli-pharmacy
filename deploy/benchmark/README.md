# 抢购接口压测（deploy/benchmark）

真实接口 `POST /api/v1/activities/{activityId}/reserve` 的可重复压测：
真实 MySQL / Redis / Kafka、真实认证与幂等键、合成用户数据。
方法、结果与局限见 `docs/PERFORMANCE_BENCHMARK.md`；脱敏原始结果在 `results/`。

## 环境

两种方式二选一，端口一致（MySQL 13306 / Redis 16379 / Kafka 19092 / 后端 18081）：

1. Docker Compose（可复现配置）：

   ```bash
   docker compose -f deploy/benchmark/compose.benchmark.yml up -d --build
   # 切换分桶数：BENCH_STOCK_BUCKETS=1 docker compose -f deploy/benchmark/compose.benchmark.yml up -d backend
   ```

   报告中的数字是在无 Docker 的 VM 上用原生进程测的（版本与端口相同）；
   compose 方式的绝对值会随容器 CPU/IO 限额与卷位置变化，见报告「局限」。

2. 原生进程：自行启动同版本 MySQL 8.4 / Redis 7.4 / Kafka 4.3，
   后端 jar 以 compose 文件中 backend 的环境变量启动（限流/TTL 为测试专属覆盖，
   其余保持应用默认）。

## 依赖与造数

```bash
pip install pymysql redis requests   # k6 需单独安装（报告用 1.3.0）
cd deploy/benchmark
python3 seed_users.py 120000         # 合成用户 -> data/users.csv（勿对生产执行）
```

连接参数全部走环境变量：`BENCH_APP_URL`、`BENCH_DB_HOST/PORT/USER/PASSWORD/NAME`、
`BENCH_REDIS_HOST/PORT`、`BENCH_KAFKA_BOOTSTRAP`、`K6_BIN`、`BENCH_DIR`、`BENCH_USERS_CSV`。
默认值即上面的本地压测口径（合成口令，仅限本地）。

## 运行

```bash
python3 scenarios.py ladder base     # 场景 A 阶梯并发 10..1000（库存充足）
python3 scenarios.py scarce base     # 场景 B：1000 抢 100、10000 抢 1000
python3 scenarios.py bucket-a 4      # 分桶全链路（先按桶数重启后端）
python3 lua_bench.py                 # reserve.lua 独立层对照（直连 Redis）
python3 lua_bench2.py                # Lua 层补充场景（倾斜/碎片/释放重约）
python3 reset_state.py               # 阶段间清理（须先停后端）
```

每轮运行自动完成：建活动 → 1s 采样（进程 CPU/RSS、DB 进度、MySQL/Redis 状态）
→ k6 闭环加压（每迭代独立用户+唯一幂等键）→ 等异步终态（排空）→
Redis/DB 对齐等待 → 对账断言（超卖/少卖/重复/负库存/Redis=MySQL/活动=批次/FEFO/
无挂起/Outbox 清空）→ `results/<name>.json`。

注意：入口受理（PROCESSING）不等于建单成功；报告分别给出入口 QPS、
受理 TPS 与建单 TPS。售罄/限流的快速响应不计入有效吞吐。
