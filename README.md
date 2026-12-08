# PayGuard

Multi-tenant payments platform with real-time fraud scoring and merchant analytics.

**Targets:**
- 5,000 payments/s peak and 50M payments/day;
- 99.95% payment-API availability;
- p99 < 300 ms payment creation and p99 < 100 ms fraud scoring;
- analytics over 1B+ rows in < 2 s;
- zero lost payments and zero duplicate charges.

> **Status: all 8 phases complete.**
> - Eight backend services and shared libraries with 197 JUnit/Testcontainers tests; SpotBugs gates the build.
> - `dashboard-web` with 25 component tests and 4 Playwright browser tests.
> - A 19-container local stack with seed data, a Helm chart and CI/CD pipelines.
> - A full-stack browser journey, 6 chaos scenarios, k6 load scripts and a ClickHouse benchmark.
> - 15 alerts, each linked to a runbook.
>
> **Read first:**
> - [final review](docs/11-final-review.md): requirements traceability, self-critique, known limitations, what's next;
> - [FMEA](docs/10-fmea.md);
> - [verification results](#verification-results-phases-78).
>
> Scale targets are designed but **not yet proven** on production-sized infrastructure.

## Build and test

Requires Java 21 and Docker (Testcontainers starts PostgreSQL 17, Redis 7.4, Kafka 3.9 and ClickHouse 25.8).

```bash
./gradlew build          # compiles everything, runs all tests
```

Dashboard (Node 20.19+): `cd dashboard-web && npm ci && npm run verify` (typecheck, lint, tests, build); `npm run e2e` for Playwright. See [dashboard-web/README.md](dashboard-web/README.md).

| Module | Tests | Highlights |
| --- | --- | --- |
| `libs/events` | 7 | Avro evolution rules, binary round-trip |
| `libs/common-kafka` | 8 | Schema registration before deploy (all 20 schemas; incompatible changes refused); schema-id preload makes outbox writes independent of the registry, and readiness waits for it |
| `libs/common-db` | 4 | Java UUIDv7 helpers byte-identical to the SQL functions (500 random cases) |
| `services/fraud-service` | 14 | Rules + model, card-testing attack caught via real Redis velocity, degraded mode < 100 ms with Redis down, provider contract, decision publishing never blocks scoring, warm-up mode leaves no velocity trace |
| `services/ledger-service` | 16 | Replay-safe postings, freeze → rejection, settlement, 10 concurrent payouts never overspend, Kafka end-to-end with duplicate delivery |
| `services/payment-service` | 31 | Happy path + outbox events, fraud decline skips acquirer, fraud timeout → fallback, idempotent replay, 8 concurrent duplicates → 1 payment, lost acquirer response recovered, refunds bounded, tenant isolation, forged card metadata rejected, Redis outage → DB idempotency, payouts, compensation |; bank accounts from merchant-service (503 + safe retry on outage) |; fraud review queue (approve = capture, reject = void, 24 h auto-reject) |
| `services/merchant-service` | 30 | AWS KMS envelope keyring (encryption context = AAD, legacy blobs readable), onboarding, If-Match settings, sealed API-key and signing secrets (AAD-bound, KEK rotation), revocation via MerchantState, SSRF-safe URL rules, RLS isolation, outbox + tombstones, internal API contract |
| `services/notification-service` | 28 | Signed webhooks in the public Event shape, idempotent fan-out, retry schedule + dashboard resend, rotation dual signatures, deletion cancels pending, SSRF resolver, backlog gauges for storm alerts |
| `services/api-gateway` | 18 | HMAC (tamper, stale, replay, unknown), rate limit + Retry-After, revocation in seconds, header allow-list, full OIDC login + CSRF + logout, ops identity, SSE through the proxy |
| `dashboard-web` | 25 + 4 e2e | Vitest + MSW: CSRF, problem handling, widget error isolation, SSE frames, virtualised paging, If-Match/412, secrets shown once; Playwright on the production build with axe (incl. colour contrast) |
| `services/analytics-ingestor` | 18 | Row mapping per topic, block/intent protocol (MockConsumer), crash after insert → no double count (facts and rollups), DLT, ClickHouse outage → pause and resume without loss |
| `services/analytics-api` | 23 | Summary/timeseries/breakdown/transactions/alerts vs real ClickHouse + contract, keyset paging, tenant isolation, ops audit, SSE frames and alerts, 3-stream limit via Redis |

## Run the full stack

Requires Docker with about 10 GB of memory, Java 21 and Node 20+.

```bash
tools/stack.sh up        # dev keys → jars → images → 19 containers; waits for the dashboard and the Debezium connectors
tools/stack.sh seed 500  # demo data through the real flows: onboarding, API key, then 500 signed payments
open http://localhost:8088          # ops/ops (platform admin) or merchant/merchant
tools/stack.sh status | logs <service> | down
```

The stack runs the real infrastructure, nothing mocked:
- Postgres with **Debezium** outbox CDC, Kafka and the schema registry;
- both Redis instances, ClickHouse, and **Keycloak** for sign-in;
- the 8 services, plus nginx serving the dashboard.

On a running stack:

```bash
cd dashboard-web && npx playwright test -c playwright.fullstack.config.ts   # browser journey across every service
tools/chaos/chaos.sh all                                                    # 6 failure scenarios (needs the journey's API key)
node tools/loadgen/payguard.mjs pool --count 5000 > tools/load/k6/card-pool.json
docker run --rm --network payguard_default -v "$PWD/tools/load/k6:/scripts" grafana/k6:0.57.0 run \
  -e BASE_URL=http://dashboard:8080 -e KEY_ID=... -e KEY_SECRET=... -e RATE=50 /scripts/payments.js
tools/bench/clickhouse-benchmark.sh 20000000 3g                            # standalone; stop the stack first
```

## Deploy

- **Kubernetes:** one Helm chart, [deploy/helm/payguard](deploy/helm/payguard), with `values-staging.yaml` for staging.
  - Per service: Deployment, HPA, PDB, NetworkPolicy (on top of a default-deny), ExternalSecret and IRSA service account.
  - Shared: Linkerd mTLS, maintenance CronJobs, and burn-rate alerts in a PrometheusRule.
- **CI** ([ci.yml](.github/workflows/ci.yml)), in order:
  - workflow lint (actionlint) and contracts;
  - `./gradlew build` (SpotBugs plus all tests);
  - dashboard checks and Playwright;
  - Helm lint, kubeconform, and promtool on every alert rule;
  - images with a Trivy gate and SBOM;
  - the full-stack journey and chaos suite.
- **CD** ([cd.yml](.github/workflows/cd.yml)):
  1. register schemas (an incompatible schema fails the pipeline);
  2. staging via `helm --atomic`;
  3. production after manual approval;
  4. a 10-minute SLO guard that rolls back automatically.

Operations guide: [docs/09-operations.md](docs/09-operations.md). Runbooks: [docs/runbooks](docs/runbooks/README.md).

## Verification results (Phases 7–8)

Measured on a development laptop (Docker Desktop, about 10 GB, all 19 containers on one machine). These runs check correctness and catch regressions. Capacity targets need production-sized infrastructure; run the same scripts against staging.

| Check | Result |
| --- | --- |
| Full-stack journey (Playwright, fresh stack) | Passed in 22 s. Ops signs in through Keycloak and onboards a merchant → the merchant signs in and creates an API key in the UI → a signed payment is captured with a real fraud score (0 fallbacks) → ledger balance via Debezium → dashboard tile via ClickHouse → logout ends the session |
| Chaos (`tools/chaos/chaos.sh all`, fresh stack) | 6/6 passed: Redis down (10/10 captured via DB idempotency); fraud-service down (fallback approves small and declines large payments, flagged unscored); Debezium down (payments accepted, ledger caught up after restart); ClickHouse paused (all events arrive, no duplicates); payment-service SIGKILL mid-traffic (nothing left in AUTHORIZING); schema registry down during a restart (new pod stays not ready, then ready without restart) |
| k6 payments, 50/s open arrival for 60 s (3,001 creates) | 0 failed requests; 96% captured (the rest are model review/decline decisions on synthetic data, plus 2.4% fallback). Laptop latency p50 157 ms, p95 589 ms, p99 757 ms. The p99 < 300 ms target is for production hardware |
| ClickHouse benchmark, 20 M events (2.3 GiB), 3 GB container | All 6 dashboard queries: p95 525–626 ms over 30 runs, including about 50 ms of docker exec overhead (N5 target: < 2 s at 1B rows on ClickHouse Cloud) |
| CDC heartbeat | All replication slots return to about 10 kB within 60 s after a payments-only burst. Without it, the idle merchants slot retained all WAL |
| Cold start (ADR-0028 §8) | First 100 payments after a cold restart: 1 fallback (fraud-service restarted, previously 26), 0 (payment-service restarted) |
| Static analysis | SpotBugs clean in all 14 Java modules; actionlint clean; promtool: 25 rules valid; Helm lint and kubeconform |
| Backend / dashboard | `./gradlew build`: 197 tests, 0 failures. `npm run verify`: type check, lint, 25 tests, build |

Running the whole system found eleven defects that every unit and Testcontainers test had passed. Examples:
- a pod could report ready while unable to write any event during a schema-registry outage;
- the fraud-fallback alert was blind to a stopped fraud-service;
- idle replication slots pinned WAL;
- the CI workflow itself was invalid YAML.

All of them, with RPN before and after the fix, are in the [FMEA](docs/10-fmea.md#failure-modes-found-by-running-the-system-phases-78); see also ADR-0028 §9 and ADR-0029.

## Verify the contracts

Requires Java 21, Docker and Node 20+.

```bash
bash tools/verify-contracts.sh
```

| Step | What it proves |
| --- | --- |
| Avro (`./gradlew :libs:events:test`) | 33 schema files compile to Java; evolution rules (enum defaults, nullable defaults, uuid ids, no float money) hold; binary round-trip |
| OpenAPI (Redocly) | 5 specs (public, dashboard, 3 internal) lint with zero errors and warnings |
| PostgreSQL (`tools/verify-postgres.sh`) | 4 service schemas apply on PostgreSQL 17; 25 contract tests run **as the application roles**: idempotency, tenant isolation (RLS), money invariants, optimistic locking, partition pruning, append-only ledger, balanced entries, deterministic replay protection, late-capture balance correctness |
| ClickHouse (`tools/verify-clickhouse.sh`) | Retried batches are not double counted (facts **and** rollups), rollup numbers are right, row policies isolate tenants and fail closed |
| Redis (`tools/verify-redis.sh`) | Token bucket, idempotency claim/complete/release, velocity features (sliding window, distinct cap) |

## Architecture at a glance

```mermaid
flowchart LR
  M["Merchant backend"] -- "HMAC-signed REST" --> GW["api-gateway"]
  U["Dashboard users"] -- "HTTPS + session (BFF)" --> GW
  GW --> PAY["payment-service<br/>state machine · saga · outbox"]
  GW --> MER["merchant-service"]
  GW --> AAPI["analytics-api<br/>queries · SSE feed"]
  PAY -- "sync, 150 ms" --> FR["fraud-service<br/>rules · velocity · ML"]
  PAY -- "sync" --> ACQ["Acquirer (external / simulator)"]
  PAY --> PDB[("Postgres")]
  FR --> RF[("redis-fraud")]
  GW --> RC[("redis-core")]
  PAY --> RC
  PDB -. "Debezium CDC" .-> K{{"Kafka + Schema Registry"}}
  K --> LED["ledger-service<br/>double-entry · event-sourced"]
  K --> NOT["notification-service<br/>webhooks"]
  K --> ING["analytics-ingestor"]
  K --> AAPI
  LED --> LDB[("Postgres")]
  ING --> CH[("ClickHouse")]
  AAPI --> CH
  NOT -- "signed webhooks" --> M
```

Full C4 context and container diagrams, service-boundary justification, the critical-path sequence and latency budget, and CAP choices per component: **[docs/03-architecture.md](docs/03-architecture.md)**.

## Documents

| Document | Contents |
| --- | --- |
| [01 — Requirements](docs/01-requirements.md) | Functional and non-functional requirements, 12 explicit assumptions, scope, open questions |
| [02 — Capacity planning](docs/02-capacity-planning.md) | QPS, Little's-law concurrency, Postgres, Kafka (partition math), Redis memory, ClickHouse storage, compute, cost drivers |
| [03 — Architecture](docs/03-architecture.md) | C4 diagrams, service boundaries, payment critical path, latency budget, saga, consistency/CAP table, DR summary |
| [04 — State machines](docs/04-payment-state-machine.md) | Payment, refund and payout states, transitions, invariants, events per transition |
| [05 — Event catalog](docs/05-event-catalog.md) | Every topic: schemas, producer, consumers, key, partitions, retention, guarantees |
| [06 — Sequence diagrams](docs/06-sequence-diagrams.md) | Happy path, fraud decline, failure with compensation, webhook retry |
| [07 — Data model](docs/07-data-model.md) | PostgreSQL and ClickHouse tables, partitioning, constraints, access control |
| [08 — Redis key catalog](docs/08-redis-key-catalog.md) | Every key: type, TTL, owner, script, purpose |
| [09 — Operations](docs/09-operations.md) | Environments, delivery pipeline, testing pyramid, observability, data maintenance |
| [10 — FMEA](docs/10-fmea.md) | 37 failure modes rated S × O × D with detection, mitigation and evidence; highest remaining risks |
| [11 — Final review](docs/11-final-review.md) | Requirement-by-requirement traceability, self-critique, known limitations, prioritized next steps |
| [Runbooks](docs/runbooks/README.md) | One per alert: confirm, mitigate, afterwards; DR failover; secret compromise |

### Contracts

| Contract | Location |
| --- | --- |
| Public merchant API + webhooks (OpenAPI 3.1) | [contracts/openapi/public/payguard-v1.yaml](contracts/openapi/public/payguard-v1.yaml) |
| Dashboard BFF API (incl. SSE) | [contracts/openapi/dashboard/dashboard-v1.yaml](contracts/openapi/dashboard/dashboard-v1.yaml) |
| Internal APIs (fraud, ledger, merchant) | [contracts/openapi/internal](contracts/openapi/internal) |
| Kafka event schemas (Avro) | [libs/events/src/main/avro](libs/events/src/main/avro) |
| PostgreSQL migrations (Flyway) | `services/*/src/main/resources/db/migration`, shared helpers in [libs/common-db](libs/common-db/src/main/resources/db/common) |
| ClickHouse migrations | [analytics/clickhouse/migrations](analytics/clickhouse/migrations) |
| Redis Lua scripts | [contracts/redis/lua](contracts/redis/lua) |

### Architecture Decision Records

| ADR | Decision |
| --- | --- |
| [0001](docs/adr/0001-record-architecture-decisions.md) | Record decisions as ADRs (format) |
| [0002](docs/adr/0002-service-boundaries.md) | 8 backend services; refunds and payouts stay in payment-service; merge candidates named |
| [0003](docs/adr/0003-saga-hybrid-orchestration.md) | Hybrid saga: orchestrated decision path (sync fraud + write-ahead), choreographed reactions |
| [0004](docs/adr/0004-postgresql-oltp-no-sharding-at-launch.md) | PostgreSQL per service; time partitioning; no sharding at launch (with trigger) |
| [0005](docs/adr/0005-transactional-outbox-with-debezium.md) | Transactional outbox published by Debezium CDC |
| [0006](docs/adr/0006-kafka-topics-and-delivery-semantics.md) | Topic naming, keys, partition math, per-path delivery semantics, retries/DLT, lag |
| [0007](docs/adr/0007-avro-schema-registry-compatibility.md) | Avro + Schema Registry, FULL_TRANSITIVE compatibility |
| [0008](docs/adr/0008-redis-topology-and-failure-policies.md) | Two Redis clusters; fail-open/closed policy per use case; stampede protection |
| [0009](docs/adr/0009-idempotency.md) | Idempotency at four layers; Postgres is the guarantee |
| [0010](docs/adr/0010-ledger-double-entry-event-sourced.md) | Double-entry, event-sourced ledger; event sourcing nowhere else |
| [0011](docs/adr/0011-clickhouse-ingestion-and-table-design.md) | External ingestor; MergeTree design; rollups; dedup tokens |
| [0012](docs/adr/0012-realtime-dashboard-sse.md) | SSE for the live feed, with coalesced frames |
| [0013](docs/adr/0013-security-pci-scope-authn-tenant-isolation.md) | PCI scope reduction, HMAC API keys, OIDC + BFF, layered tenant isolation |
| [0014](docs/adr/0014-build-and-code-structure.md) | Gradle multi-module, hexagonal services, JdbcClient over JPA |
| [0015](docs/adr/0015-runtime-platform-and-deployment.md) | EKS + managed data stores; Compose locally; zero-downtime deploys |
| [0016](docs/adr/0016-concurrency-resilience-and-gateway.md) | Virtual threads + explicit bulkheads; Resilience4j policies; SCG Server MVC |
| [0017](docs/adr/0017-internal-sync-apis-rest.md) | Internal sync calls: REST/JSON, not gRPC |
| [0018](docs/adr/0018-multi-region-dr.md) | Warm-standby DR (RPO ≤ 60 s, RTO ≤ 30 min); backups |
| [0019](docs/adr/0019-observability-and-slos.md) | OpenTelemetry stack; SLOs, error budgets, burn-rate alerts |
| [0020](docs/adr/0020-dashboard-frontend-stack.md) | React 18 + Vite + TanStack + ECharts |
| [0021](docs/adr/0021-data-retention-and-gdpr.md) | Retention, PII minimisation, crypto-shredding for erasure |
| [0022](docs/adr/0022-contract-phase-corrections.md) | Corrections found by the contract checks: UUIDv7 range partitioning, 7-day idempotency table, deterministic ids, posting-time balance watermark, signed card metadata, MV dedup windows |
| [0023](docs/adr/0023-clickhouse-cloud-topology.md) | ClickHouse Cloud topology; shard routing only for self-managed |
| [0024](docs/adr/0024-phase3-implementation-decisions.md) | Phase 3 refinements (batch-consumer DLT, HTTP/1.1, DB idempotency for follow-ups, lock-free jobs) and known gaps |
| [0025](docs/adr/0025-analytics-pipeline-implementation.md) | Replay-safe ingestion (offset-metadata intent), ClickHouse tenant isolation, query protection, live-feed back-pressure |
| [0026](docs/adr/0026-edge-merchant-and-webhook-services.md) | Gateway as a small MVC proxy, BFF details, envelope-encrypted secrets, webhook delivery and SSRF defences |
| [0027](docs/adr/0027-dashboard-implementation.md) | Dashboard client rules, rendering large data, failure isolation, accessibility, review queue |
| [0028](docs/adr/0028-delivery-operations-and-verification.md) | Images, local stack, Helm, pipeline gates, KMS, tracing, PKCE, startup warm-up, CDC heartbeat; defects found end to end |
| [0029](docs/adr/0029-final-review-corrections.md) | Final review: readiness waits for schema ids, caller-side alerts, corrections (retry topics, stampede), contract testing approach, no feature flags yet, SpotBugs gate, seed data |

## Patterns deliberately *not* used (and why)

| Pattern | Why not |
| --- | --- |
| Event sourcing outside the ledger | No requirement needs payment-state replay; outbox events + attempt history already give the audit trail (ADR-0010) |
| Kafka transactions (EOS v2) | No Kafka → Kafka processing; every sink is idempotent instead (ADR-0006) |
| Database sharding at launch | One primary has ~3× headroom; keys are shard-ready (ADR-0004) |
| gRPC | One high-volume internal call doesn't justify a third schema language (ADR-0017) |
| Active-active multi-region | Breaks the latency budget for ledger consistency (ADR-0018) |
| Redis-based distributed locks for money | Money-safety locks are Postgres row locks; Redis locks only for non-critical job leadership, fail-closed (ADR-0008, ADR-0010) |
| Separate payout / refund / config services | Share aggregate invariants with payments; no scaling, security or consistency reason to split (ADR-0002) |

## Repository structure

```
payguard/
├── README.md
├── docs/
│   ├── 01-…11-*.md                   # requirements … operations, FMEA, final review
│   ├── adr/                          # 29 architecture decision records
│   └── runbooks/                     # one per alert, DR failover, secret compromise
├── contracts/                        # OpenAPI (public, dashboard, internal), Redis Lua scripts
├── analytics/clickhouse/migrations/  # versioned ClickHouse DDL
├── build-logic/                      # Gradle convention plugins (Java, Spring, Avro, SpotBugs)
├── config/spotbugs/                  # static-analysis exclusions, each with its reason
├── libs/                             # events (Avro), common-db, common-kafka, common-web, common-security, common-test
├── services/                         # api-gateway, payment, fraud, ledger, merchant, notification, analytics-ingestor, analytics-api
│   └── <service>/src/main/java/com/payguard/<service>/{domain,application,adapter/{in,out}}
├── dashboard-web/                    # React 18 + TS; e2e/ (stubbed API), e2e-fullstack/ (real stack)
├── deploy/
│   ├── docker/                       # one Dockerfile for all services, dashboard image, nginx template
│   ├── compose/                      # local stack: Postgres, Debezium, Kafka, registry, Redis x2, ClickHouse, Keycloak
│   └── helm/payguard/                # one chart, map of services
├── tools/
│   ├── stack.sh, dev-keys.sh         # local stack lifecycle and generated dev secrets
│   ├── loadgen/                      # signed API client CLI (payments, balance, k6 card pool)
│   ├── load/k6/                      # open-model load scripts
│   ├── chaos/chaos.sh                # failure scenarios
│   ├── bench/                        # ClickHouse benchmark
│   └── release/slo-guard.sh          # post-deploy error-budget guard
└── .github/                          # ci.yml, cd.yml, dependabot.yml
```

## Prerequisites (from Phase 3)
Java 21, Docker (Compose v2). Gradle comes via the wrapper. Node 20+ for the dashboard.
