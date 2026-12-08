# 11 — Final review: self-critique, known limitations, what I would do next

Written for the architecture board. The review checked every requirement of the brief, every ADR and every runbook against the code **and the running system**. Results that weren't measured are labelled as such.

## Verdict
- **The correctness core is sound and has evidence behind it.** No lost payments, no duplicate charges, a balanced append-only ledger, and tenant isolation at three layers. Each is covered by tests, and the failure behaviour by six chaos scenarios that run in CI against the real stack.
- **Scale is designed, not proven.**
  - The 5,000 payments/s and 1B-row targets rest on the capacity model.
  - The laptop runs show 50 payments/s, and 20 M rows at p95 ≤ 626 ms.
  - Nobody should sign off capacity until the same scripts run on staging hardware.
- **The review found real defects, and running the system was what found them.** Phases 7–8 fixed eleven defects that no unit or integration test could see:
  - pods that reported ready but couldn't write events;
  - an alert blind to the outage it was named after;
  - replication slots pinning WAL;
  - an invalid CI file;
  - and more (see [10-fmea.md](10-fmea.md#failure-modes-found-by-running-the-system-phases-78)).

  The lesson is in the roadmap: the full-stack suite is the most valuable test layer here, and it must keep running in CI.

## 1. Requirements traceability
Status legend:
- ✅ **met**, with evidence;
- 🟡 **designed**, but not proven at the target, or partly built;
- ❌ **not built**, with the reason.

### Business targets (brief §1)
| Target | Status | Evidence / gap |
| --- | --- | --- |
| 5,000 payments/s peak, 50M/day | 🟡 | Capacity model (doc 02); partitioned schemas; HPA. Measured only on a laptop: 50/s with 0 errors |
| 99.95% payment API availability | 🟡 | Multi-AZ, PDBs, `maxUnavailable: 0`, burn-rate alerts, SLO guard. Can't be measured before production |
| p99 < 300 ms create | 🟡 | Latency budget (doc 03). The laptop with all 19 containers gives p99 757 ms; production hardware is untested |
| p99 < 100 ms fraud scoring | ✅ / 🟡 | Engine-side p99 41–72 ms on the laptop (`latency_micros`); not tested at peak |
| Analytics over 1B rows < 2 s | 🟡 | 20 M rows: all six dashboard queries p95 525–626 ms. 1B rows only by extrapolation |
| Zero lost payments | ✅ | Transactional outbox and CDC; chaos `connect` and `crash`; recovery job |
| Zero duplicate charges | ✅ | Idempotency with a Postgres guarantee ("8 concurrent duplicates → 1 payment"); acquirer reference reuse |

### Stack (brief §2)
| Item | Status | Notes |
| --- | --- | --- |
| Java 21, Spring Boot 3, virtual threads | ✅ | Virtual threads on request handling, velocity lookups, warm-up, decision publishing |
| Kafka | ✅ | 9 topics (including `cdc.heartbeat.v1`), DLTs, Avro and the registry |
| Redis: idempotency, rate limiting, velocity, sessions | ✅ | Two clusters with fail policies per use case (ADR-0008) |
| Redis: caching | 🟡 | Caches are in-process (Caffeine), invalidated by events. Redis isn't used as a shared cache: no use case needed one (ADR-0029 §4) |
| Redis: distributed locks | ✅ (by omission) | Money uses Postgres row locks, and the jobs are lock-free (ADR-0024). The brief says "only where unavoidable": nowhere was |
| Redis: token blacklist | 🟡 | API-key revocation propagates by event to the gateway's cache in seconds; dashboard sessions are server-side in Redis. No JWT denylist, because internal JWTs live 60 s |
| ClickHouse | ✅ | MergeTree family, rollup MVs, row policies, dedup tokens |
| React 18 + TS | ✅ | Strict TS, TanStack Query, SSE, virtualized tables, axe tests |

### Services (brief §3)
All nine exist, each with its own bounded context and tests (ADR-0002 gives the microservice-vs-module reasoning and names merge candidates). Remaining functional gaps:
- **payment-service:** payouts stop at `PENDING` (no bank-rail integration); refunds with an unknown acquirer outcome stay `PENDING`.
- **notification-service:** failing endpoints are paused, not auto-disabled.
- **dashboard-web:** no member management.

### Practices (brief §4)
| Area | Status | Where / gap |
| --- | --- | --- |
| Database per service, OLTP vs OLAP | ✅ | ADR-0004, ADR-0011 |
| Outbox + CDC, no dual writes | ✅ | ADR-0005; heartbeat (ADR-0028 §9); schema preload (ADR-0029 §1) |
| Idempotency with DB fallback and TTL | ✅ | ADR-0009; chaos `redis` |
| Saga (hybrid) | ✅ | ADR-0003; compensation test |
| CQRS | ✅ | analytics-api over ClickHouse |
| Optimistic locking | ✅ | Version checks; If-Match/412 in the dashboard |
| Event sourcing for the ledger only | ✅ | ADR-0010 |
| Topic design, keys, partition math, retention, compaction | ✅ | ADR-0006, doc 05 |
| Schema registry and evolution | ✅ | ADR-0007; registration before deploy |
| EOS vs at-least-once per topic | ✅ | ADR-0006 (EOS not needed; every sink idempotent) |
| DLTs, **retry topics**, poison messages | 🟡 | DLTs and poison handling yes. Retry topics were replaced by blocking retries; the ADR now says so (ADR-0029 §3) |
| Consumer lag and back-pressure | ✅ | Lag alert; ingestor pause/resume |
| Redis key design, Lua token bucket, sliding windows, HA topology, fail policies | ✅ | Doc 08, ADR-0008, verify-redis |
| Cache-aside and stampede protection | 🟡 | Single-flight only (ADR-0029 §4) |
| ClickHouse engines, keys, TTL, codecs, LowCardinality, MVs, dedup | ✅ | ADR-0011, ADR-0025, verify-clickhouse |
| Circuit breakers, bulkheads, timeouts, jittered retries | ✅ | ADR-0016 |
| Graceful degradation, rate limiting, load shedding | ✅ | Fallback policy; token bucket; gateway concurrency limit |
| Graceful shutdown, zero-downtime deploys | ✅ | Probes, preStop, `maxUnavailable: 0`, readiness gates |
| OIDC/JWT for users, HMAC for merchants | ✅ | Keycloak + BFF with PKCE; HMAC with nonce and timestamp |
| RBAC and tenant isolation at API, query and data layers | ✅ | Tests in every service |
| PCI-aware design (tokens, encryption, secrets, audit) | ✅ / 🟡 | Raw PAN never enters; KMS envelope encryption; External Secrets. Audit goes to a log stream, not yet the audit topic |
| OWASP, input validation, webhook signatures | ✅ | CSP and security headers, validation, SSRF defences, signed webhooks with rotation |
| Structured logs with correlation and trace ids | ✅ | JSON logs, request ids, W3C trace context in outbox headers |
| Metrics (RED/USE), tracing (OTel) | ✅ | Micrometer and Prometheus, OTLP |
| **Dashboards** | ❌ | No Grafana dashboards are committed; alerts and raw metrics only |
| SLIs, SLOs, error budgets, probes | ✅ | ADR-0019; 15 alerts, checked by promtool in CI |
| API: OpenAPI 3, versioning, cursors, RFC 7807, idempotency, webhook contract | ✅ | `contracts/openapi`, Redocly lint in CI |
| Frontend: features, strict TS, server state, SSE, virtualization, code splitting, error boundaries, a11y, i18n-ready, 100k+ points | ✅ | ADR-0020, ADR-0027 |

### Non-functional deliverables (brief §5)
| Item | Status |
| --- | --- |
| Capacity planning | ✅ doc 02 |
| FMEA | ✅ [doc 10](10-fmea.md) (this phase) |
| CAP choices per component | ✅ doc 03 §6 |
| Multi-region / DR with RPO and RTO | ✅ designed (ADR-0018, runbook); 🟡 never rehearsed |
| Retention, GDPR/PII, backups | ✅ ADR-0021, ADR-0018 |
| Cost and scaling strategy | ✅ doc 02 (cost drivers), HPA signals |

### Engineering practices (brief §6)
| Item | Status |
| --- | --- |
| Hexagonal services, DDD tactics | ✅ ArchUnit rules in every service |
| Gradle multi-module with shared libs | ✅ |
| Unit, Testcontainers, e2e, load, chaos | ✅ 197 JUnit tests; 25 dashboard tests; full-stack journey; 6 chaos scenarios; k6 |
| Contract tests (Pact or Spring Cloud Contract) | 🟡 OpenAPI schema validation on both sides instead (ADR-0029 §5) |
| Load tests **proving** the SLOs | 🟡 Scripts ready; proof needs staging hardware |
| CI/CD with static analysis, dependency and image scans | ✅ SpotBugs, `-Werror`, ESLint, Trivy, `npm audit`, SBOM, kubeconform, promtool, actionlint; CD with schema registration and the SLO guard |
| Compose with one command and seed data | ✅ `tools/stack.sh up` then `seed` |
| Kubernetes / Helm | ✅ One chart; lint and kubeconform in CI |
| Flyway and versioned ClickHouse SQL | ✅ |
| Feature flags | ❌ Deliberately not built (ADR-0029 §6); config management ✅ |

### Documentation (brief §7)
| Item | Status |
| --- | --- |
| README with C4 diagrams | ✅ (context and container in doc 03; component level per service is in the package structure, not drawn) |
| ADRs with options and consequences | ✅ 29 ADRs |
| Sequence diagrams (four required) | ✅ doc 06 |
| Event catalog | ✅ doc 05 |
| Runbooks for the five named incidents | ✅ consumer lag, Redis, ClickHouse insert failures, **ledger mismatch** and **webhook storm** (the last two added in this phase), plus six more |

## 2. Self-critique against the failure modes
The FMEA ranks the risks; this section challenges the design choices behind them.

1. **Eight microservices for one team is a lot.** ADR-0002 justifies each boundary by scaling, security or consistency. But we deploy them as one Helm release at one SHA, so we pay the distributed-systems costs without getting independent deploys:
   - network failure modes;
   - eventual consistency;
   - 19 containers just to run locally.

   If the organization stays one team, I'd merge merchant-service and notification-service (both low volume, same data) and keep the money path (gateway, payment, fraud, ledger) separate. The contracts and the Avro compatibility rules keep either path open.
2. **The fraud call sits on the critical path.** It's the right product choice: decline before authorizing. But it makes fraud-service's latency our latency, and three of the eleven defects found were fraud-path cold or idle effects. The fallback policy is a strength, but merchants choosing `ALLOW_ALL` take unbounded fraud exposure during an outage. The dashboard should warn when they pick it.
3. **The ledger is asynchronous.** Balances lag captures by the Kafka hop. Payouts can't overspend (synchronous reservation with row locks), so the cost is only staleness. But there's no automated reconciliation, so a lost or wrong posting is found by a person (FMEA D9, RPN 108). For a payments company, that is the first thing to automate.
4. **Debezium was worth it, but it costs operational knowledge.** It gives low latency and no polling load. Running it on a shared-WAL Postgres server raised three non-obvious problems:
   - heartbeats need an outbox row;
   - filtered records don't commit offsets;
   - each pod needs its schema ids before it's ready.

   A polling publisher would have avoided all three, at the cost of database load and latency. I'd still choose Debezium at this volume, but the runbook and the chaos scenario aren't optional.
5. **One region.** DR is designed (warm standby, RPO ≤ 1 min, RTO ≤ 30 min) but never rehearsed. An unrehearsed failover is a hope, not a capability.
6. **The capacity claims rest on a model.** The k6 and benchmark scripts exist, and the laptop runs show correctness under load. Throughput on real hardware, partition counts under real skew, and pool sizes are all unmeasured.
7. **Observability is mostly alerts.** There are no dashboards (Grafana JSON), so an on-call engineer starts from raw PromQL. Each runbook gives the queries, but dashboards would shorten diagnosis.
8. **Some ADRs over-promised.** Retry topics, stampede jitter, a DLT re-drive tool and the Grafana dashboards were in ADRs but not in code. ADR-0029 corrects the record. The process fix: check ADR claims against the code before marking a phase done (this review did it once, at the end).

## 3. Known limitations (current, consolidated)
| Area | Limitation | Impact |
| --- | --- | --- |
| Capacity | Targets not proven on production-sized infrastructure | Sign-off risk |
| Payouts | No bank-rail integration; payouts stay `PENDING` after reservation | Feature incomplete |
| Refunds | Unknown acquirer outcomes stay `PENDING`; no reconciliation job | FMEA P13 (RPN 126) |
| Ledger | Reconciliation is a documented query, not a scheduled job; no correcting-entry API | FMEA D9 (RPN 108) |
| Authorizations | No alert on payments stuck in `AUTHORIZING` | FMEA P9 (RPN 160) |
| API keys | No anomaly detection for leaked keys | FMEA S2 (RPN 144) |
| Releases | No canary; rollback is automatic but only after a burn | FMEA R1 (RPN 105) |
| Webhooks | Failing endpoints are paused but never auto-disabled; at-least-once delivery relies on merchant dedupe | FMEA N2, N3 |
| Kafka | Blocking retries can pause a partition for up to 60 s; DLT re-drive is a manual procedure | ADR-0029 §3 |
| Analytics | Payouts and audit events aren't in ClickHouse; audit goes to a log stream, not `audit.event.events.v1` | Ops reporting gap |
| Observability | No Grafana dashboards | Slower diagnosis |
| Gateway | Fixed per-upstream concurrency limit (no adaptive limiter) | Shedding may be too early or too late |
| Dashboard | No member management; English only (strings externalized); no async exports | Product gaps |
| Live feed | No SSE load test (k6 lacks SSE) | Stream limits unproven |
| PII columns | `customer_email_enc` / `customer_phone_enc` exist in the payments schema but are never written (only keyed hashes are stored) | Unused columns; decide: drop, or encrypt with KMS |
| DR | Never rehearsed | See critique 5 |
| Contracts | No consumer-driven contracts | ADR-0029 §5 |
| Feature flags | None | ADR-0029 §6 |

## 4. What I would do next
Ordered by risk reduction per unit of effort. Effort is in engineer-weeks for one engineer who knows the code.

### Before the first production payment
| # | Work | Why (FMEA / limitation) | Effort |
| --- | --- | --- | --- |
| 1 | **Capacity proof on staging:** k6 at 5,000/s, the 1B-row ClickHouse benchmark, tune pools, partitions and HPA from the results | Every 🟡 business target | 2–3 |
| 2 | **Stuck-authorization gauge and alert** (`AUTHORIZING` older than 2 min) | P9, RPN 160 | 0.5 |
| 3 | **Scheduled ledger reconciliation** (CronJob running the runbook query daily, alerting on any row) plus a reviewed correcting-entry API | D9, RPN 108 | 1.5 |
| 4 | **Refund reconciliation job** (same pattern as payment recovery) | P13, RPN 126 | 1 |
| 5 | **Payout lifecycle with a bank rail** (or a settlement-file adapter) | Feature gap | 3–4 |
| 6 | **DR game day** in the standby region; record the real RTO and RPO | Critique 5 | 1 (plus ops time) |
| 7 | **Grafana dashboards** per service and per SLO, generated from the same metric names as the alerts | Critique 7 | 1 |

### Next quarter
| # | Work | Why | Effort |
| --- | --- | --- | --- |
| 8 | Canary releases (Argo Rollouts with burn-rate analysis); add OpenFeature release flags at the same time | R1, RPN 105; ADR-0029 §6 | 2 |
| 9 | API-key anomaly detection (country, BIN or volume shifts per key) into the audit stream | S2, RPN 144 | 2 |
| 10 | Audit events to `audit.event.events.v1` and ClickHouse; ingest payouts | Analytics gap | 1.5 |
| 11 | Webhook endpoint auto-disable, with merchant notification | N3 | 1 |
| 12 | DLT re-drive tool (`tools/dlt` with dry-run and rate limit) | ADR-0029 §3 | 0.5 |
| 13 | Adaptive gateway concurrency limit, tuned from step 1's data | Limitation | 1 |
| 14 | Decide the unused PII `*_enc` columns: drop, or encrypt with KMS | Limitation | 0.5 |

### Later, when the trigger happens
| Trigger | Then |
| --- | --- |
| Services need independent releases | Split the Helm chart per service; Pact with a broker (ADR-0029 §5) |
| One team owns everything for a year | Merge merchant-service and notification-service (critique 1) |
| Sustained lag from transient errors on one consumer | Retry topics for that consumer only (ADR-0029 §3) |
| Credential lookups spike every TTL period | TTL jitter and early refresh (ADR-0029 §4) |
| Sustained > 60% of measured write capacity on the payment primary, hot data > 15 TB, or p99 commit > 15 ms | Shard payment-service by `merchant_id` (ADR-0004 trigger) |
| Fraud model maturity | Real ML model behind the `RiskModel` port, with offline training from `fraud.decision.events.v1` features |
