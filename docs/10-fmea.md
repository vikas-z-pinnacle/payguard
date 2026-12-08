# 10 — Failure Mode and Effects Analysis (FMEA)

What can fail, what customers and money experience, how we find out, what limits the damage, and **the evidence** that the mitigation works. Evidence is one of:
- a test (`JUnit`, in `./gradlew build`);
- a chaos scenario (`tools/chaos/chaos.sh <name>`, run in CI);
- a measurement on the local stack (ADR-0028);
- **none**, which is stated, not hidden.

## Rating scales
Ratings are engineering judgement, made consistently. RPN = S × O × D (1–1000). It ranks the work; it is not a probability.

| | 1 | 3 | 5 | 7 | 9–10 |
| --- | --- | --- | --- | --- | --- |
| **S** (severity of the effect) | Invisible to customers | Internal or analytics only; delayed data | Degraded merchant experience; delays | Payments failing or wrongly decided | Money wrong, lost or duplicated; data exposed |
| **O** (occurrence, **with** prevention controls in place, at target scale) | Practically never | Once a year or less | A few times a year | Monthly | Weekly or more |
| **D** (detection: chance it goes unnoticed) | Alert within minutes, plus a test or chaos scenario | Alert, no automated proof | Found by a scheduled check or a person | Found only when a customer complains | Not detectable by us |

## Payment path

| ID | Component | Failure mode | Effect | Detection | Prevention / mitigation | Evidence | S | O | D | RPN |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| P1 | api-gateway | Pod crash or overload | 5xx on that pod's requests; the merchant retries with the same Idempotency-Key | `PaymentApiErrorBudget*` burn-rate alerts | Stateless, HPA, PDB, `maxUnavailable: 0`; fixed per-upstream concurrency limit sheds load with 503 + Retry-After | Rate-limit and Retry-After test (GatewayIntegrationTest); shedding not load-tested | 6 | 4 | 2 | 48 |
| P2 | Merchant / network | Duplicate requests (retries, concurrent duplicates) | Would be a duplicate charge | Not needed (prevented) | Idempotency key required; Redis claim, then a Postgres unique constraint as the guarantee (ADR-0009); acquirer reference reused on recovery | "8 concurrent duplicates → 1 payment", idempotent replay tests | 10 | 1 | 2 | 20 |
| P3 | redis-core | Down or unreachable | Idempotency falls back to Postgres; rate limiting becomes a per-pod approximation; nonce replay check skipped (the 5-min HMAC timestamp window remains) | Redis alerts; payment latency | Fail-open/fail-closed per use case (ADR-0008) | Chaos `redis`: 10/10 captured | 4 | 3 | 2 | 24 |
| P4 | redis-core | Memory full (`noeviction`) | Writes fail; behaves like P3 | `RedisCoreMemoryHigh` | TTLs on every key, memory sizing (capacity §4) | Key-design tests (verify-redis) | 5 | 3 | 2 | 30 |
| P5 | fraud-service | Down, slow, or over the 150 ms budget | Payments decided by the merchant's fallback policy, flagged `risk.unscored`; fraud exposure | `FraudFallbackInUse`, **measured by the caller since Phase 8** (before, a stopped fraud-service was invisible to it, D=8 → RPN 224) | Fallback policy per merchant (THRESHOLD / ALLOW_ALL / DECLINE_ALL); circuit breaker; warm-up before ready | Chaos `fraud`; counter verified live (4/4 unavailable counted with fraud stopped) | 7 | 4 | 2 | 56 |
| P6 | redis-fraud | Down or misconfigured | Scores lack velocity features; card testing not caught | `FraudScoringDegraded` (added in Phase 8; the Phase 7 port bug ran undetected) | Degraded scoring within 40 ms; explicit port config | FraudDegradedModeTest; port bug fixed in compose and Helm | 6 | 3 | 3 | 54 |
| P7 | fraud-service | Cold pod after a deploy or scale-out | First requests miss the budget → fallback burst | `FraudFallbackInUse` | Warm-up of connections, engine and the HTTP path in a side-effect-free mode, before readiness (ADR-0028 §8) | Measured: 26 → 1 fallbacks per 100 after a cold restart | 5 | 2 | 3 | 30 |
| P8 | fraud-service | Kafka metadata expired after a quiet period | Next score blocks on metadata → fallback | `FraudFallbackInUse` | Decision publishing off the request thread; `metadata.max.idle.ms` 24 h | KafkaDecisionPublisherTest; chaos run after idle | 5 | 1 | 3 | 15 |
| P9 | Acquirer | Timeout or lost response | Payment stays `AUTHORIZING`; the shopper waits | **No alert on stuck authorizations** (recovery job logs only) | Write-ahead before the acquirer call; recovery job asks the acquirer for the status (ADR-0003) | "Lost acquirer response recovered" test; chaos `crash` | 8 | 4 | 5 | 160 |
| P10 | payment-service | Crash mid-payment | Same as P9 for in-flight payments | As P9 | As P9; graceful shutdown drains first | Chaos `crash`: nothing left in AUTHORIZING | 8 | 3 | 3 | 72 |
| P11 | Schema registry | Down while a pod starts (deploy, scale-out) | **Before Phase 8:** the new pod reported ready and failed every payment, so a rollout could take payments to zero (RPN 9×3×7 = 189). Now the new pod stays not ready and old pods keep serving | Readiness 503 (`outboxSchemas`); rollout stalls; `helm --atomic` rolls back | Schema ids preloaded before ready (ADR-0029) | SchemaPreloadTest; chaos `registry` | 5 | 3 | 2 | 30 |
| P12 | Card data | Forged or replayed card metadata | Payment with attributes the vault never issued | Rejected request | Vault JWS (ES256) verified, short expiry; raw PAN never enters PayGuard (ADR-0013) | Forged-metadata test | 10 | 1 | 2 | 20 |
| P13 | Refunds | Acquirer outcome unknown | Refund stays `PENDING`; the merchant can't tell if the shopper was refunded | **None** (log line only) | None yet: no refund reconciliation job | None | 6 | 3 | 7 | 126 |

## Data and eventing

| ID | Component | Failure mode | Effect | Detection | Prevention / mitigation | Evidence | S | O | D | RPN |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| D1 | Postgres | Primary failover | Seconds of write errors; merchants retry idempotently | Error-budget alerts | Multi-AZ, Hikari reconnect, idempotent retries | Runbook only | 7 | 3 | 2 | 42 |
| D2 | Postgres | Connection pool saturated | Latency, then timeouts | `DatabasePoolSaturated` | Pool per service, bulkheads (ADR-0016) | None under load | 6 | 4 | 2 | 48 |
| D3 | Postgres (shared WAL) | A quiet database's replication slot pins WAL | Disk fills, then the database stops: a full outage. **Before Phase 7's fix** RPN 9×6×4 = 216 | `OutboxReplicationSlotLag` | CDC heartbeat through the outbox (ADR-0028 §9) | Measured: all slots back to ~10 kB within 60 s | 9 | 1 | 2 | 18 |
| D4 | Debezium / Connect | Down | Events wait in the outbox; ledger, webhooks and analytics delayed; payments unaffected | `OutboxReplicationSlotLag`, `ConsumerLagGrowing` | Outbox in the same transaction (ADR-0005); slot keeps the position | Chaos `connect`: ledger caught up after restart | 5 | 4 | 2 | 40 |
| D5 | Kafka | Cluster unavailable | Like D4; fraud decision events dropped (analytics only, counted) | Consumer and producer errors, lag alerts | Outbox buffers; best-effort topics documented (ADR-0005) | Not chaos-tested (Connect stopped instead) | 5 | 2 | 3 | 30 |
| D6 | Kafka consumers | Poison message | Partition paused for up to 30–60 s, then parked in the DLT | `DeadLetterTopicReceivingRecords` | Blocking retries with back-off, then DLT (ADR-0029 corrects ADR-0006 on retry topics) | Ingestor and ledger DLT tests | 4 | 4 | 2 | 32 |
| D7 | Schema evolution | Incompatible schema deployed | Consumers can't read new events | CD fails before deploying | `registerSchemas` with compatibility checks; FULL_TRANSITIVE (ADR-0007) | SchemaRegistrationTest | 7 | 3 | 1 | 21 |
| D8 | ledger-service | Behind (lag) | Balances stale; payouts can only under-pay (reservation locks the row) | `ConsumerLagGrowing` | Batch consumer; payouts reserve synchronously against the ledger | "10 concurrent payouts never overspend" test | 4 | 4 | 2 | 32 |
| D9 | Ledger correctness | A capture without a posting, or a wrong amount (bug, lost event) | Wrong merchant balance and payouts | **Manual reconciliation query** (runbook ledger-mismatch); no scheduled job or alert | Balanced entries enforced by triggers; append-only; deterministic ids make replay safe | Reconciliation query verified (detects a hidden posting) | 9 | 2 | 6 | 108 |
| D10 | ClickHouse | Down, paused or slow | Dashboards stale; no data lost | `AnalyticsDataStale`, `ClickHouseInsertFailures` (renamed from the misleading `WebhookIngestFailures`) | Ingestor pauses and resumes; offset-metadata intent (ADR-0025) | Chaos `clickhouse`: all events arrive, no duplicates | 3 | 4 | 2 | 24 |
| D11 | ClickHouse | Duplicate rows on a retried insert | Inflated dashboard numbers | Rollup tests | Insert dedup tokens; ReplacingMergeTree where needed | verify-clickhouse; ingestor crash test | 4 | 2 | 3 | 24 |
| D12 | analytics-api | Expensive query | Slow dashboard for everyone | `AnalyticsQueryLatencyBudgetBurn` | Query limits and timeouts per user (ADR-0025); rollups | Benchmark: p95 ≤ 626 ms at 20 M rows | 3 | 4 | 3 | 36 |

## Downstream, security and platform

| ID | Component | Failure mode | Effect | Detection | Prevention / mitigation | Evidence | S | O | D | RPN |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| N1 | notification-service | Merchant endpoint down / webhook storm | Late webhooks; backlog | `WebhookDispatchBehind`, `WebhookBacklogGrowing` (added in Phase 8; before: no alert, D=8) | Retry schedule with jitter; per-endpoint breaker and concurrency cap; `SKIP LOCKED` scale-out | Backlog gauges test; retry and resend tests | 3 | 6 | 3 | 54 |
| N2 | Webhooks | Duplicate delivery (at-least-once) | Merchant processes an event twice unless they dedupe by event id | Not detectable by us | Stable event ids; signed timestamps; documented contract | Idempotent fan-out test (our side only) | 5 | 4 | 9 | 180 |
| N3 | Webhooks | Endpoint failing for days | Wasted retries until the 72 h expiry | Backlog alerts | Breaker pauses (max 1 h); no auto-disable | Breaker unit tests | 2 | 5 | 3 | 30 |
| S1 | Tenancy | Cross-tenant read through a query bug | Data exposure | Tests; audit log | Three layers: API scope, Postgres RLS, ClickHouse row policies that fail closed (ADR-0013) | Tenant isolation tests in every service | 10 | 1 | 5 | 50 |
| S2 | API keys | Merchant key leaked | Fraudulent API use on that merchant | Hard: needs anomaly detection we don't have | Revocation in seconds; HMAC (secret never sent); per-key rate limits; audit trail | Revocation test | 8 | 3 | 6 | 144 |
| S3 | KMS | Unavailable | New merchant secrets can't be sealed or unwrapped; cached credentials keep working | Error rates | Credential caches in the gateway and notification-service | KmsKeyringTest (fake KMS); no outage test | 6 | 2 | 4 | 48 |
| S4 | Keycloak | Down | Dashboard sign-in fails; existing sessions and the merchant API are unaffected | Synthetic sign-in check (not built) | Sessions in Redis; the API doesn't depend on OIDC | None | 3 | 3 | 5 | 45 |
| S5 | Clocks | Skew on a client or node | HMAC requests rejected (timestamp window) | 401 rate | NTP; 5-minute window | HMAC stale-timestamp test | 5 | 2 | 4 | 40 |
| R1 | Release | Bad code deploy | Errors or wrong behaviour on new pods | SLO guard (10 min), burn-rate alerts | `helm --atomic`, readiness gates, automatic rollback on a fast burn | slo-guard script; no canary | 7 | 5 | 3 | 105 |
| R2 | Configuration | Wrong value (e.g. the Redis port in Phase 7) | Silent degradation | Specific alerts now exist for the failures seen (P5, P6, D3) | Explicit config for every endpoint in Helm; full-stack e2e in CI | Full-stack journey and chaos in CI | 6 | 3 | 4 | 72 |
| R3 | Region | Regional outage | Payments down until failover (RTO 30 min, RPO ≤ 1 min) | Provider and SLO alerts | Warm standby (ADR-0018) | Runbook only; **never rehearsed** | 10 | 1 | 4 | 40 |
| R4 | Kafka partitions | Hot merchant on merchant-keyed topics (payouts, webhook deliveries) | Lag for that merchant's partition only | `ConsumerLagGrowing` | Payment topics keyed by payment id; merchant keying only where ordering per merchant is required | None | 3 | 4 | 3 | 36 |

## Highest remaining risks (RPN ≥ 100)
These drive the roadmap in [11-final-review.md](11-final-review.md#what-i-would-do-next).

| ID | RPN | Why it ranks high | Next step |
| --- | --- | --- | --- |
| N2 | 180 | At-least-once delivery is the industry norm, but we can't see merchant-side duplicates | Accepted. Keep event ids stable; publish idempotency guidance and a sample verifier |
| P9 | 160 | A stuck authorization blocks a shopper, and nothing alerts on it | Gauge of `AUTHORIZING` older than 2 min, plus an alert (a cheap query on an indexed status) |
| S2 | 144 | Leaks are found late | Per-key anomaly detection (sudden country, BIN or volume changes) feeding the audit stream |
| P13 | 126 | Unknown refund outcomes stay `PENDING` silently | Refund reconciliation job (same pattern as payment recovery) |
| D9 | 108 | Ledger drift is found by a manual query | Schedule the reconciliation daily as a CronJob, alerting on any rows |
| R1 | 105 | No canary: a bad build reaches all pods before the SLO guard reacts | Progressive delivery (Argo Rollouts canary with the same burn-rate analysis) |

## Failure modes found by running the system (Phases 7–8)
Each was invisible to unit and Testcontainers tests. RPN before → after the fix:

| Failure mode | Before | After | Fixed in |
| --- | --- | --- | --- |
| Fraud scoring ran degraded everywhere (Redis port never set) | 162 | 54 | Phase 7 |
| Cold pods sent payments to the fallback policy | 240 | 30 | Phases 7–8 |
| Kafka metadata expiry blocked scoring after quiet periods | 245 | 15 | Phase 7 |
| Idle replication slot pinned WAL (disk-full risk) | 216 | 18 | Phase 7 |
| Pod ready but unable to write events during a registry outage | 189 | 30 | Phase 8 |
| `FraudFallbackInUse` blind to a stopped fraud-service | 224 | 56 | Phase 8 |
| No alert for a webhook storm | 144 | 54 | Phase 8 |
| CI workflow file was invalid YAML (no CI would have run) | n/a (delivery) | caught by actionlint in CI | Phase 8 |
