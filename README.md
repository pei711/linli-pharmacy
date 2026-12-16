# 邻里药房 Neighborhood Pharmacy

基于 `linli-zhiying` 增量改造的社区药房双边服务平台，围绕**高并发抢购、高性能读、高可用隔离降级与库存守恒自愈**设计，覆盖附近门店检索、OTC 药品预约与核销、FEFO 批次效期库存及 AI 辅助入库/经营。全仓库共 **293 个 Git 追踪代码文件、38,907 行代码**（含 Spring Boot 后端、Vue 前端、OCR FastAPI 服务、Flyway V1–V12 迁移与 Docker/验证脚本）。生产环境公网演示：<http://111.230.167.35/>。

[English](README.en.md)

## 已实现并验证

- **高并发抢购与异步建单**：入口令牌桶限流（`PharmacyTokenBucketRateLimiter`）+ Redis Lua 库存分桶与空桶顺延漂移（`activity-init.lua` / `reserve.lua`）打散单 Key 热点并原子预占；MySQL 本地事务写预约记录与 Outbox，后台投递 Kafka 异步建单，消费端按批次有效期加 ID 升序加行锁执行 FEFO 扣减。`1,000` 并发抢 `100` 库存压测零超卖且账实一致。
- **多级缓存与查询加速**：`Caffeine + Redis` 两级缓存承接门店与效期高频查询，写后通过原子版本号失效、Redis `Pub/Sub` 广播与短 TTL 兜底保障多实例一致，互斥锁重建与空值缓存（配合布隆过滤器 fail-open）防击穿穿透；批次表建 FEFO 联合索引 `idx_batch_fefo(store_id, medicine_id, expire_date, id)` 消除 `filesort`。
- **慢调用隔离与降级兜底**：以独立有界线程池（`AiInboundBulkheadExecutor`，`AbortPolicy`）隔离 AI/OCR 慢调用，并内置 `CLOSED / OPEN / HALF_OPEN` 超时熔断器，`1.5s` 模拟慢调用压测下核心预约 P99 由 `3,036 ms` 降至 `57.25 ms`；Redis 异常时经过收紧的降级令牌桶切换至 MySQL 带 `version` 条件的乐观锁更新（`V12` 迁移）保住预约主链路。
- **库存守恒与故障自愈**：每批次维护可用、活动预留、订单预留、隔离四账及数据库 `CHECK` 非负与守恒约束；支持动态临期禁售与召回时单订单短事务 FEFO 跨批重分配（`120` 组并发压测 `0` 错账、`0` 违规核销）；结合全局幂等键、超时预占释放、定时缓存-库表偏差对账（`ReservationRecoveryJob.reconcileStockDrift`）及 `9/9` 服务器故障注入（重复消费、Offset 中断、DLT 重投、Outbox 恢复、MySQL 闪断、缓存失效、AI 经营评估 `20/20` 真实模型调用与重启恢复）均自动恢复。Maven 后端测试 `mvn test` **39/39 全部通过**。
- **门店工作台与 AI 能力**：经营助手已接入真实模型工具调用（生产实测来源 `LANGCHAIN4J_AGENT`，`RULES_FALLBACK` 仅作降级）；OCR 入库链路支持规范校验、SKU 建议、草稿乐观锁、店主人工审核与入库幂等键。

> **演示与实测边界说明**：合成演示账号手机号 `19900000001`，门店 ID `900010`；处方药不可参加线上预约。OCR 候选持久化与审核事务经 mock 上游与 15 项合成文本/表格规则测试验证；扫描版 PDF 的真实 PaddleOCR 推理准确率与 2 GiB 主机峰值尚未单测（服务器主机内存上限 `1,898 MiB`、Compose 容器总预算 `1,600 MiB`）。本地无 Docker Redis 时，Lua 分桶/空桶漂移通过脚本键路由断言与 1,000 线程并发 CAS 压测验证，DB 乐观锁降级与定时对账在 H2 MySQL 模式下实测通过。

## 系统架构

![邻里药房系统架构](docs/assets/linli-pharmacy-architecture.png)

- **写链路（高并发抢购）**：令牌桶限流 → Redis Lua 分桶/空桶漂移原子预占 → MySQL 预约意图 + Outbox 同事务 → Kafka 幂等消费 → FEFO 升序行锁落账（Redis 故障时自动降级 MySQL 条件乐观锁）。
- **读链路（高性能查询）**：Caffeine L1 → Redis L2（版本号失效 + Pub/Sub 广播 + TTL + 互斥锁/空值防护）→ MySQL FEFO 联合索引。
- **自愈与隔离**：有界线程池 + 超时熔断隔离 AI/OCR 慢调用；四账 `CHECK` 守恒 + 超时释放 + 定时缓存库表对账。

## 代码规模概览

> 统计口径：`git ls-files` 已追踪源码、前端、SQL、Lua 与部署脚本（已排除构建产物），截至 2026-12-16。

| 维度 | 文件数 | 总行数 | 非空行数 | 说明 |
| --- | ---: | ---: | ---: | --- |
| **仓库代码总计** | **293** | **38,907** | **35,122** | 业务/前端/部署源码 `33,857` 行 · 后端单测与压测 `5,050` 行 |
| Java | 168 | 12,500 | 11,063 | Spring Boot 业务服务、限流熔断、FEFO/召回、Outbox/Kafka、39 项测试与压测 |
| JavaScript | 9 | 12,214 | 11,080 | Vue 前端逻辑与门店工作台交互 |
| CSS + HTML | 34 | 6,965 | 6,498 | 顾客端与工作台页面及赛博朋克/标准样式 |
| Python | 24 | 4,687 | 4,096 | FastAPI OCR 服务、压测与验证脚本 |
| Shell / YAML | 35 | 1,663 | 1,573 | Docker Compose 编排、故障注入验证与环境配置 |
| SQL | 17 | 604 | 561 | 初始库表与 Flyway `V1–V12` 增量迁移 |
| Lua | 6 | 274 | 251 | 库存分桶初始化、空桶漂移预占、超时释放与取消回补脚本 |

## 原项目保留能力

- 浏览店铺和分类、查看店铺详情、发现附近店铺。
- 浏览探店笔记，支持点赞、关注、签到、优惠券和秒杀订单等功能。
- 登录后创建和查看店铺预约。
- 使用可配置的 AI Skills 生成评价摘要、回复草稿、探店笔记草稿、优惠券文案和短视频脚本。
- 登录后的 AI 商家顾问可以调用业务工具；预约创建仍走当前登录用户的业务流程。
- 用户可从店铺详情发起实时咨询；WebSocket 接收消息，Kafka 通过 `push-topic` 实时推送、`store-topic` 异步写入 MySQL，解耦消息投递与持久化。
- 可选开启只读 MCP 查询接口，用于查询店铺、分类和优惠券。配置 `MCP_API_TOKEN` 前，MCP 接口默认关闭。

## Docker Compose 快速启动

需要 Docker Desktop 和 Compose v2。AI 模型密钥是可选的；不配置密钥时，浏览等功能仍可使用，但 AI 调用无法生成内容。

```bash
cp .env.example .env
# 编辑 .env，填入 DeepSeek API Key 后即可使用聊天和 AI Skills。
docker compose up --build
```

打开 <http://localhost:8080>。前端通过同源地址访问后端。MySQL 映射到 `127.0.0.1:3307`；Redis 只在 Compose 网络内部开放。

首次启动会创建表结构和少量合成店铺/分类演示数据。MySQL 数据卷非空后不会再次执行初始化脚本。要重置演示数据库和 Redis 数据，运行 `docker compose down -v` 后重新启动。

## 不使用 Docker 运行后端

需要 Java 17+、Maven 3.9+、MySQL 8+、Redis 7+ 和 Kafka。创建数据库后，按顺序执行：

```text
db/mysql/001-schema.sql
db/mysql/002-demo-data.sql
db/mysql/003-chat.sql
```

按需设置 `DB_URL`、`DB_USERNAME`、`DB_PASSWORD`、`REDIS_HOST`、`REDIS_PORT` 和 `KAFKA_BOOTSTRAP_SERVERS`，然后运行：

```bash
cd AI-dianping-backend
mvn spring-boot:run
```

使用 AI 功能还需要配置 `AI_BASE_URL`、`AI_API_KEY` 和 `AI_MODEL_NAME`。`MCP_API_TOKEN` 为可选项；未设置时 `/mcp` 返回 HTTP 503。启用后用 `Authorization: Bearer <token>` 认证。MCP 只注册只读的店铺、分类和优惠券查询工具。

即时通信需要 Kafka。全新 Compose 数据卷会执行 `db/mysql/003-chat.sql` 建表；已有数据库需手动执行该迁移。商家账号通过 `tb_shop_owner` 关联店铺，例如先确认用户和店铺 ID，再执行：

```sql
INSERT INTO tb_shop_owner (shop_id, user_id) VALUES (店铺ID, 商家用户ID)
ON DUPLICATE KEY UPDATE user_id = VALUES(user_id);
```

顾客从店铺详情点击“联系商家”发消息；商家使用映射的账号打开 `chat.html?shopId=店铺ID` 回复。WebSocket STOMP CONNECT 帧使用 `authorization` 原生头传入登录 token。生产端在 Kafka 事务中将同一消息写入 `push-topic` 和 `store-topic`；独立消费组分别负责 WebSocket 实时推送和 MySQL 异步落库，会话历史通过 MySQL 查询。两个 Kafka Topic 的写入具备事务性，但 Kafka 与 MySQL 之间不构成跨系统事务。

## 测试

运行后端单元测试：

```bash
cd AI-dianping-backend
mvn test
```

测试不依赖本机 MySQL 或 Redis。GitHub Actions 会在 Java 17 环境运行相同的 Maven 测试命令。

## 配置项

| 变量 | 用途 | 默认值 |
| --- | --- | --- |
| `DB_URL` | JDBC 连接串 | Compose 本地 MySQL，端口 3307 |
| `DB_USERNAME` / `DB_PASSWORD` | 数据库账号 | `hmdp` / 仅供本地开发的密码 |
| `REDIS_HOST` / `REDIS_PORT` | Redis 连接 | Compose 外默认为 `localhost:6379` |
| `KAFKA_BOOTSTRAP_SERVERS` | Kafka Broker 地址 | Compose 内部 `kafka:19092`；本地运行默认为 `localhost:9092` |
| `KAFKA_PUSH_TOPIC` | 实时推送 Topic | `push-topic` |
| `KAFKA_STORE_TOPIC` | 异步落库 Topic | `store-topic` |
| `AI_BASE_URL` | OpenAI 兼容 API 地址 | `https://api.deepseek.com` |
| `AI_API_KEY` | DeepSeek API Key | `.env.example` 中为占位值，需替换 |
| `AI_MODEL_NAME` | 对话模型 | `deepseek-v4-flash` |
| `MCP_API_TOKEN` | MCP 接口 Bearer Token | 留空表示关闭 |

不要提交 `.env` 或生产凭据。部署到本机以外前，请修改开发环境数据库密码。

## 目录结构

- `AI-dianping-backend/`：Spring Boot API、业务服务、AI Skills、顾问工具和 MCP 服务。
- `AI-dianping-frontend/html/hmdp/`：Vue 静态前端。
- `AI-dianping-frontend/conf/nginx.conf`：本地及 Compose 使用的 Nginx 配置。
- `db/mysql/`：建表脚本和合成演示数据，不包含导入的用户账号、手机号或探店笔记。

## 当前限制

- 短信登录需要接入短信服务，仓库没有包含短信服务配置。
- AI 聊天和内容生成需要可用的模型服务密钥。
- Compose 中 Kafka 为单 Broker 开发配置，不提供生产环境所需的副本容灾；商家需由管理员在 `tb_shop_owner` 中配置。
- 本仓库所列延迟、吞吐、并发与故障恢复指标均对应各自明确的测试负载与验证脚本（见正文实测边界说明），不直接等同于无条件生产 SLA。
- 这是学习/演示项目。用于生产前还需评估认证、限流、存储和部署配置。

## 贡献与安全

贡献步骤见 [CONTRIBUTING.md](CONTRIBUTING.md)，漏洞报告方式见 [SECURITY.md](SECURITY.md)。源码来源见 [UPSTREAM.md](UPSTREAM.md)。本仓库使用 MIT License，详见 [LICENSE](LICENSE)。
前端第三方依赖声明见 [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md)。
