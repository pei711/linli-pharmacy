# Neighborhood Pharmacy (linli-pharmacy) — High-Concurrency & High-Availability Pharmacy Platform

An incremental community pharmacy platform built atop `linli-zhiying`, engineered around **high-concurrency flash reservations, low-latency reads, fault-isolated degradation, and conservation-enforced self-healing**. It covers nearby store discovery, batch-backed OTC reservations & pickup verification, FEFO expiry-aware inventory, and an AI operations & inbound workbench. Across **293 git-tracked code files (38,907 lines)**, it spans a Spring Boot modular monolith, Vue frontend, FastAPI OCR sidecar, Flyway `V1–V12` migrations, and Docker verification suites. Live demo: <http://111.230.167.35/>.

[简体中文版](README.md)

## Implemented and verified

- **High-Concurrency Writes & Async Order Creation**: Ingress token-bucket rate limiter (`PharmacyTokenBucketRateLimiter`) + sharded Redis Lua stock buckets with empty-bucket drift (`activity-init.lua` / `reserve.lua`) eliminate single-key contention and atomically pre-reserve inventory; MySQL writes the request and Outbox event in one transaction, Kafka drives idempotent consumers, and ascending row locks enforce FEFO ledger updates. Under a `1,000`-user / `100`-stock load test, `0` oversells occurred with full ledger reconciliation.
- **Multi-Level Caching & Query Acceleration**: Bounded `Caffeine` L1 + `Redis` L2 cache serves hot store/expiry reads with versioned invalidation, `Pub/Sub` cross-instance eviction, short-TTL fallback, mutex rebuild, and null-value protection (with fail-open Bloom initialization). Composite index `idx_batch_fefo(store_id, medicine_id, expire_date, id)` eliminates `filesort` on FEFO queries.
- **Slow-Call Isolation & Degradation Fallback**: Isolates AI/OCR calls in a bounded bulkhead thread pool (`AiInboundBulkheadExecutor`, `AbortPolicy`) paired with a `CLOSED / OPEN / HALF_OPEN` timeout circuit breaker, cutting reservation P99 under `1.5s` simulated AI slow calls from `3,036 ms` to `57.25 ms`. On Redis outage, requests pass a tighter fallback token bucket and degrade to MySQL conditional optimistic-lock updates (`V12 seckill_activity.version`).
- **Inventory Conservation & Self-Healing**: Per-batch four-account ledger (`available`, `activity_reserved`, `order_reserved`, `quarantined`) enforced by database `CHECK` conservation constraints; dynamic near-expiry sale bans and single-order short-transaction FEFO recall reallocation (`120` concurrent scenarios, `0` discrepancies); global idempotency keys, timeout reservation release, scheduled cache-vs-DB drift reconciliation (`ReservationRecoveryJob.reconcileStockDrift`), and a `9/9` server fault-injection battery (duplicate consumption, offset interruption, DLT replay, outbox recovery, MySQL outage, cache invalidation, `20/20` live LLM ops eval, and restart recovery). All **39/39** Maven backend tests (`mvn test`) pass.
- **Merchant Workbench & AI Tooling**: Operations assistant executes live model tool calls (`LANGCHAIN4J_AGENT`, with `RULES_FALLBACK` only on outage); OCR inbound pipeline enforces spec normalization, SKU suggestions, optimistic-lock draft review, and idempotent stock receipt.

> **Demo & Verification Boundaries**: Synthetic demo account `19900000001` / store `900010`; prescription medicines are excluded from online reservations. OCR candidate persistence and receipt transactions are verified against a mock OCR upstream plus 15 synthetic text/table rule tests; real scanned-PDF PaddleOCR accuracy and runtime memory peak on the 2 GiB server (1,898 MiB host limit, 1,600 MiB Compose cap) remain unmeasured. When Docker Redis is stopped locally, Lua sharding/drift is validated via key-routing assertions + 1,000-thread CAS concurrency tests, while DB optimistic-lock fallback and drift reconciliation run against embedded H2 MySQL-mode.

## Architecture

![Neighborhood Pharmacy Architecture](docs/assets/linli-pharmacy-architecture.png)

- **Write Path**: Token Bucket → Sharded Redis Lua (empty-bucket drift) → MySQL Intent + Outbox → Kafka Idempotent Consumer → FEFO Ascending Row-Lock Ledger (auto-degrades to MySQL optimistic-lock update on Redis outage).
- **Read Path**: Caffeine L1 → Redis L2 (versioned invalidation · Pub/Sub · TTL · mutex/null guard) → MySQL FEFO Composite Index.
- **Isolation & Self-Healing**: Bounded bulkhead pool + timeout circuit breaker for AI/OCR; 4-account `CHECK` constraints + timeout release + scheduled cache-DB drift reconciliation.

## Codebase Overview

> Counted from `git ls-files` tracked application, frontend, SQL, Lua, and deployment files (excluding build outputs) as of 2026-12-16.

| Breakdown | Files | Total Lines | Non-Empty Lines | Scope |
| --- | ---: | ---: | ---: | --- |
| **Total Tracked Code** | **293** | **38,907** | **35,122** | App/Frontend/Deploy `33,857` · Backend Tests & Benchmarks `5,050` |
| Java | 168 | 12,500 | 11,063 | Spring Boot services, rate limiter, circuit breaker, FEFO/recall, Outbox/Kafka, 39 tests |
| JavaScript | 9 | 12,214 | 11,080 | Vue frontend logic and merchant workbench |
| CSS + HTML | 34 | 6,965 | 6,498 | Customer & workbench pages and styling |
| Python | 24 | 4,687 | 4,096 | FastAPI OCR sidecar, load tests, and verification scripts |
| Shell / YAML | 35 | 1,663 | 1,573 | Docker Compose stacks, fault-injection suites, and configuration |
| SQL | 17 | 604 | 561 | Base schema and Flyway `V1–V12` incremental migrations |
| Lua | 6 | 274 | 251 | Sharded stock init, empty-bucket drift reserve, timeout release, and cancel restore |

## Retained upstream features

- Browse local shops and categories, view shop details, and discover nearby shops.
- Explore posts, likes, follows, check-ins, coupons, and flash-sale orders.
- Create and review restaurant reservations while signed in.
- Generate review summaries, reply drafts, blog drafts, coupon copy, and short-video scripts with configurable AI Skills.
- Use the signed-in AI consultant, which can call the application's business tools. Actions such as reservation creation still run through the authenticated user flow.
- Start real-time customer-to-shop conversations from a shop page. Kafka `push-topic` handles live delivery while `store-topic` persists messages asynchronously, decoupling delivery from storage.
- Optionally expose read-only shop and voucher lookup tools over MCP. The MCP endpoint is disabled until `MCP_API_TOKEN` is set.

## Quick start with Docker Compose

Requirements: Docker Desktop with Compose v2. An AI provider key is optional; without one, browsing features still work and AI calls will not return generated content.

```bash
cp .env.example .env
# Edit .env and set your DeepSeek API key to use chat and AI Skills.
docker compose up --build
```

Open <http://localhost:8080>. The API is proxied through the same origin. MySQL is available on `127.0.0.1:3307`; Redis is only exposed inside the Compose network.

The first startup initializes the schema and small, synthetic shop/category records. MySQL only runs files under `db/mysql` when its data volume is empty. To reset this demo database and its Redis data, run `docker compose down -v` and start it again.

## Run the backend without Docker

Use Java 17+, Maven 3.9+, MySQL 8+, Redis 7+, and Kafka. Create a database and apply these files in order:

```text
db/mysql/001-schema.sql
db/mysql/002-demo-data.sql
db/mysql/003-chat.sql
```

Set `DB_URL`, `DB_USERNAME`, `DB_PASSWORD`, `REDIS_HOST`, `REDIS_PORT`, and `KAFKA_BOOTSTRAP_SERVERS` as needed, then run:

```bash
cd AI-dianping-backend
mvn spring-boot:run
```

For AI features, also set `AI_BASE_URL`, `AI_API_KEY`, and `AI_MODEL_NAME`. `MCP_API_TOKEN` is optional; without it `/mcp` responds with HTTP 503. When enabled, use `Authorization: Bearer <token>`. The MCP tool set contains only read-only shop, category, and voucher lookups.

Instant messaging requires Kafka. A new Compose MySQL volume applies `db/mysql/003-chat.sql` automatically; apply that migration manually to an existing database. Map each shop to its merchant account in `tb_shop_owner`:

```sql
INSERT INTO tb_shop_owner (shop_id, user_id) VALUES (<shop_id>, <merchant_user_id>)
ON DUPLICATE KEY UPDATE user_id = VALUES(user_id);
```

Customers use “联系商家” on a shop detail page. The mapped shop owner can open `chat.html?shopId=<shop_id>` to reply. The STOMP CONNECT frame carries the login token in the `authorization` native header. A Kafka transaction writes each message to `push-topic` and `store-topic`; separate consumer groups handle WebSocket delivery and asynchronous MySQL persistence. The two Kafka writes are transactional, but Kafka and MySQL do not share a cross-system transaction.

## Tests

Run backend unit tests with:

```bash
cd AI-dianping-backend
mvn test
```

Tests are designed to run without a local MySQL or Redis service. The GitHub Actions workflow runs the same Maven test command on Java 17.

## Configuration

| Variable | Purpose | Default |
| --- | --- | --- |
| `DB_URL` | JDBC connection string | Local Compose MySQL on port 3307 |
| `DB_USERNAME` / `DB_PASSWORD` | Database credentials | `hmdp` / development-only password |
| `REDIS_HOST` / `REDIS_PORT` | Redis connection | `localhost:6379` outside Compose |
| `KAFKA_BOOTSTRAP_SERVERS` | Kafka broker address | `kafka:19092` in Compose; `localhost:9092` for local runs |
| `KAFKA_PUSH_TOPIC` | Real-time delivery topic | `push-topic` |
| `KAFKA_STORE_TOPIC` | Asynchronous persistence topic | `store-topic` |
| `AI_BASE_URL` | OpenAI-compatible API base URL | `https://api.deepseek.com` |
| `AI_API_KEY` | DeepSeek API key | Placeholder in `.env.example`; replace it |
| `AI_MODEL_NAME` | Chat model | `deepseek-v4-flash` |
| `MCP_API_TOKEN` | Bearer token for standalone MCP endpoint | Empty means disabled |

Never commit `.env` or production credentials. Change the development database password before exposing a deployment beyond your machine.

## Project layout

- `AI-dianping-backend/`: Spring Boot API, business services, AI Skills, consultant tools, and MCP server.
- `AI-dianping-frontend/html/hmdp/`: static Vue frontend.
- `AI-dianping-frontend/conf/nginx.conf`: local/Compose Nginx configuration.
- `db/mysql/`: schema and synthetic demo data; no imported user accounts, phone numbers, or review records.

## Current limits

- SMS login delivery requires an SMS provider configuration; the repository does not include one.
- AI chat and generation require a valid compatible provider key.
- The Compose Kafka broker is a single-node development setup without production replication; shop owners must be provisioned in `tb_shop_owner`.
- All latency, throughput, concurrency, and fault-recovery numbers reported above correspond to their stated test workloads and verification suites, and should not be extrapolated as unconditional production SLAs.
- This is a learning/demo project. Review authentication, rate limiting, storage, and deployment settings before production use.

## Contributing and security

See [CONTRIBUTING.md](CONTRIBUTING.md) for setup and pull request guidance, and [SECURITY.md](SECURITY.md) for vulnerability reports. See [UPSTREAM.md](UPSTREAM.md) for source attribution. This repository is licensed under the MIT License; see [LICENSE](LICENSE).
Frontend dependency attributions are listed in [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md).
