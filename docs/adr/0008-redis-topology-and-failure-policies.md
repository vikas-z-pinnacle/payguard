# ADR-0008: Two Redis clusters (core, fraud) in cluster mode, with an explicit policy for Redis being down

- **Status:** Accepted
- **Date:** 2026-12-04

## Context
Redis serves six use cases with very different criticality: idempotency, rate limiting, caching, fraud velocity counters, distributed locks, and the dashboard session/token denylist. Memory estimates (capacity §4): **redis-core ~21 GB**, **redis-fraud ~50 GB** and growing with card volume. Peak operations: ~30k/s core, ~100k key operations/s fraud.

Redis replication is asynchronous: a failover can lose the last writes. Nothing correctness-critical may depend on Redis alone.

## Options considered

| Option | Pros | Cons |
| --- | --- | --- |
| A. One Redis for everything | Simplest | Fraud features (largest, fastest-growing) can evict or slow idempotency and rate limiting; no bulkhead |
| B. Sentinel (one primary + replicas per deployment) | Simple client, unrestricted multi-key Lua | Memory and writes capped by one node; fraud (50 GB+) would need a very large single node with long failover and resync times |
| C. **Two clusters in cluster mode** (redis-core, redis-fraud), 3 shards × (primary + replica) each, replicas in other AZs | Bulkhead between critical and statistical data; horizontal growth; managed offerings (ElastiCache/MemoryDB cluster mode) | Multi-key commands and Lua must stay within one hash slot: requires hash-tag discipline |

## Decision
**Option C.**

- **Key convention:** `<use>:{<hash-tag>}:<rest>`, where the `{…}` part decides the slot, e.g. `idem:{m_123}:k_abc`, `rl:{key_9}:payments`, `fv:{card:fp_77}:h:2026120414`. Keys used together in one script share a hash tag. Full key catalogue in Phase 2.
- **TTL on every key** (a lint check in code review; Phase 2 key catalogue lists each TTL).
- **Eviction:** redis-core `noeviction` (silently evicting an idempotency key or rate bucket is worse than a write error; alert at 70% memory). redis-fraud `allkeys-lru` (losing an old feature only weakens a score).
- **Persistence:** core: AOF every second + daily snapshot; fraud: snapshots only (features rebuild within their window).
- **Client:** Lettuce with cluster topology refresh, 50 ms command timeout on the payment path, Resilience4j circuit breaker per cluster.

### When Redis is unavailable (fail-open vs fail-closed)

| Use case | Behaviour | Why |
| --- | --- | --- |
| Idempotency | **Fall back to Postgres** unique constraint `(merchant_id, idempotency_key)` + request hash. Correct, ~5 ms slower | Correctness can't depend on Redis (ADR-0009) |
| Rate limiting (gateway) | **Fail open** to an in-process token bucket per pod (merchant limit ÷ pod count) | Availability of the payment API beats limit precision; the WAF still blocks floods |
| Fraud velocity features | **Degrade**: score with rules that don't need velocity; response marked `degraded=true`; the merchant's fallback policy applies to high amounts | Fraud protection weakens briefly but payments continue (ADR-0003) |
| Caches (merchant config, API-key metadata) | Fall back to the in-process L1 cache (Caffeine, 30 s TTL), then the owning service, with request coalescing | Two-level cache; a Redis outage only raises latency |
| Distributed locks (recovery job, payout scheduler leadership) | **Fail closed**: the job skips this run and retries later | Running twice risks double payouts; running late is harmless |
| Dashboard sessions / token denylist | **Fail closed** for dashboard sessions (users re-authenticate); merchant HMAC API unaffected | Can't verify revocation → don't accept the session |

### Cache stampede protection (cache-aside)
*Corrected by [ADR-0029 §4](0029-final-review-corrections.md): only single-flight loading (Caffeine) is implemented; jittered TTLs and early refresh are not.*
- In-process single-flight per key (Caffeine async loading), so one pod issues one reload.
- Jittered TTLs (±10%) so keys don't expire together.
- Probabilistic early refresh for hot keys.
- Merchant config is also kept fresh **by events** (`merchants.merchant.state.v1`), so TTL expiry is a backstop, not the main refresh path.

## Consequences
- Positive: an outage of either cluster has a defined, tested behaviour; fraud memory growth can't hurt idempotency or rate limits.
- Negative: two clusters to operate; hash-tag discipline required; `noeviction` on core means memory alerts must be acted on.
- **Gave up:** strict global rate limits during a Redis outage (per-pod approximation instead).

## Revisit when
redis-fraud > 70% memory at 3 shards → add shards (online resharding). If ElastiCache failover times (typically seconds to tens of seconds) breach the latency SLO, evaluate MemoryDB (durable multi-AZ log) for redis-core.
