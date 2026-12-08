# 08 — Redis Key Catalog

Two clusters (ADR-0008). Key format: `<use>:{<hash tag>}:<rest>`. The `{…}` hash tag decides the cluster slot: keys touched together by one Lua script **must** share it. Every key has a TTL.

Lua scripts: [`contracts/redis/lua`](../contracts/redis/lua), verified by `tools/verify-redis.sh`.

## redis-core: `noeviction`, AOF every second

| Key | Type | TTL | Owner | Script / command | Purpose |
| --- | --- | --- | --- | --- | --- |
| `idem:{<merchant_id>}:<idempotency_key>` | hash `state, fp, resource_type, resource_id, http_status` | 30 s lease → 24 h on completion | payment-service | `idempotency_claim/complete/release.lua` | Fast-path idempotency (DB is the guarantee) |
| `rl:{<api_key_id>}:<route_class>` | hash `tokens, ts` | capacity ÷ rate + 1 s | api-gateway | `token_bucket.lua` | Per-key rate limit; route classes `payments`, `reads`, `payouts` |
| `rl:{dash:<user_sub>}:<route_class>` | hash | same | api-gateway | `token_bucket.lua` | Dashboard per-user limits |
| `nonce:{<api_key_id>}:<nonce>` | string | 600 s | api-gateway | `SET NX EX` | HMAC replay protection |
| `cache:merchant:{<merchant_id>}` | string (JSON) | 300 s ± 10 % | gateway, payment | `GET`/`SET` | Merchant config L2 cache (L1 = in-process, 30 s) |
| `cache:apikey:{<api_key_id>}` | string (JSON, **no secret**) | 300 s ± 10 % | api-gateway | `GET`/`SET` | Key metadata (scopes, status, merchant) |
| `lock:job:<job_name>` | string (owner token) | 30 s, renewed | all services | `SET NX PX` + compare-and-delete | Job leadership (recovery, purge, payout batch). Fail closed (ADR-0008) |
| `spring:session:payguard:sessions:<id>` | hash (Spring Session) | 30 min idle, 8 h absolute | api-gateway | Spring Session | Dashboard BFF sessions |
| ~~`deny:jti:<jti>`~~ | — | — | — | — | Not used: tokens never leave the BFF, so deleting the session revokes access (ADR-0026 §3) |
| `sse:{<user_sub>}:streams` | sorted set: stream id → last heartbeat (ms) | 35 min, refreshed by heartbeats | analytics-api | `sse_stream_acquire.lua`, `ZADD XX` (heartbeat every 15 s), `ZREM` | Max 3 live streams per user; streams silent for 45 s (dead pod) are dropped |

Never stored in Redis: API-key secrets, webhook signing secrets, PII.

## redis-fraud: `allkeys-lru`, snapshots only

All written by fraud-service through `velocity.lua`: one call per entity per scoring, four calls pipelined.

| Entity | Counts key (`hash`) | Distinct key (`zset`) | Distinct window | TTL |
| --- | --- | --- | --- | --- |
| Card | `fv:{card:<fingerprint>}:h` | `fv:{card:<fingerprint>}:d`: IP hashes | 24 h | 25 h |
| IP | `fv:{ip:<ip_hash>}:h` | `fv:{ip:<ip_hash>}:d`: card fingerprints | **10 min** | 25 h |
| Device | `fv:{dev:<device_hash>}:h` | `fv:{dev:<device_hash>}:d`: card fingerprints | 24 h | 25 h |
| Customer email | `fv:{email:<email_hash>}:h` | `fv:{email:<email_hash>}:d`: card fingerprints | 24 h | 25 h |
| Merchant | `fv:{m:<merchant_id>}:h` | (none) | — | 25 h |

- **Counts hash fields:** `<epoch_hour>:c` (count) and `<epoch_hour>:a` (amount, minor units). Buckets older than 24 h are pruned in the same script.
- **Features returned:** last-60-minute count (sliding-window-counter estimate), 24 h count, 24 h amount, and the distinct count in the window (exact; capped at 1,000 members to bound memory under attack).

Examples of rule inputs:
- "cards per IP in 10 min" = IP distinct;
- "IPs per card in 24 h" = card distinct;
- "card attempts last hour" = card count_60m.

## Memory (from capacity plan §4)
- redis-core: ~21 GB (idempotency dominates at ~16 GB).
- redis-fraud: ~50 GB.

Alert at 70% of `maxmemory`. On redis-core, `noeviction` turns memory pressure into write errors, which degrade to the Postgres paths (ADR-0008); they are never silent loss.
