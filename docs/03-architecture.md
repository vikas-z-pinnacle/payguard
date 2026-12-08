# 03 — High-Level Architecture

## 1. System context (C4 level 1)

```mermaid
flowchart LR
  merchantApp["Merchant backend<br/>(integrates via REST + webhooks)"]
  merchantUser["Merchant user<br/>(dashboard)"]
  opsUser["PayGuard ops / risk analyst<br/>(dashboard)"]
  payguard(["PayGuard platform<br/>payments, fraud scoring, ledger, analytics"])
  vault["Card vault / tokenisation provider<br/>(PCI DSS Level 1, external)"]
  acquirer["Acquirer / processor<br/>(card networks, external)"]
  idp["Identity provider<br/>(OIDC: Keycloak)"]
  bank["Bank payout rail<br/>(external)"]

  merchantApp -- "HMAC-signed REST: payments, refunds, payouts" --> payguard
  payguard -- "Signed webhooks" --> merchantApp
  merchantUser -- "HTTPS (OIDC session)" --> payguard
  opsUser -- "HTTPS (OIDC session)" --> payguard
  merchantApp -. "Card data tokenised in browser/app;<br/>PayGuard only sees tokens" .-> vault
  payguard -- "Authorise / capture / refund with vault token" --> acquirer
  acquirer -- "Detokenise" --> vault
  payguard -- "Payout instructions" --> bank
  payguard -- "Login, tokens" --> idp
```

PayGuard sits **outside the cardholder-data environment**. Raw card numbers flow browser → vault → acquirer and never reach our services (A5, ADR-0013).

## 2. Containers (C4 level 2)

```mermaid
flowchart TB
  subgraph edge["Edge"]
    lb["Load balancer + WAF<br/>(TLS 1.3, DDoS protection)"]
    gw["api-gateway<br/>Spring Cloud Gateway (MVC, virtual threads)<br/>HMAC/JWT auth, rate limit, validation"]
  end

  subgraph core["Payment core (synchronous path)"]
    pay["payment-service<br/>payment state machine, saga orchestrator,<br/>idempotency, outbox"]
    fraud["fraud-service<br/>rules + velocity features + ML score"]
    payDb[("PostgreSQL<br/>payments")]
  end

  subgraph money["Money movement"]
    ledger["ledger-service<br/>double-entry, append-only, event-sourced"]
    ledgerDb[("PostgreSQL<br/>ledger")]
  end

  subgraph merchant["Merchant management"]
    merch["merchant-service<br/>onboarding, API keys, webhook config, fraud policy"]
    merchDb[("PostgreSQL<br/>merchants")]
    notif["notification-service<br/>webhook delivery, retries, DLQ"]
    notifDb[("PostgreSQL<br/>deliveries")]
  end

  subgraph analytics["Analytics (CQRS read side)"]
    ingest["analytics-ingestor<br/>Kafka → batched inserts"]
    aapi["analytics-api<br/>queries + live feed (SSE)"]
    ch[("ClickHouse<br/>3 shards × 2 replicas")]
  end

  web["dashboard-web<br/>React 18 + TypeScript (static, CDN)"]
  kafka{{"Kafka (6 brokers, 3 AZ)<br/>+ Schema Registry (Avro)<br/>+ Kafka Connect (Debezium)"}}
  rcore[("redis-core<br/>idempotency, rate limits,<br/>cache, locks, denylist")]
  rfraud[("redis-fraud<br/>velocity features")]
  kc["Keycloak (OIDC)"]

  lb --> gw
  gw -- "REST" --> pay
  gw -- "REST" --> merch
  gw -- "REST + SSE" --> aapi
  gw --> rcore
  pay -- "REST (sync, 150 ms timeout)" --> fraud
  pay --> payDb
  pay --> rcore
  pay -- "REST (sync): payout fund reservation" --> ledger
  fraud --> rfraud
  ledger --> ledgerDb
  merch --> merchDb
  notif --> notifDb

  payDb -. "CDC (Debezium outbox)" .-> kafka
  ledgerDb -. "CDC (Debezium outbox)" .-> kafka
  merchDb -. "CDC (Debezium outbox)" .-> kafka
  fraud -- "decision events (best effort)" --> kafka
  kafka --> ledger
  kafka --> notif
  kafka --> ingest
  kafka --> aapi
  kafka --> pay
  ingest --> ch
  aapi --> ch
  web --> lb
  web -. "login" .-> kc
  gw -. "JWKS" .-> kc
```

## 3. Service boundaries: microservice or module?

The brief asks us to justify each boundary. A boundary earns a separate deployable only if at least one of these holds: **(a)** materially different scaling profile, **(b)** different failure/blast-radius requirement, **(c)** different consistency or compliance regime, **(d)** different security sensitivity. Team autonomy alone is not enough for a single team.

| Service | Bounded context | Why separate | Verdict |
| --- | --- | --- | --- |
| api-gateway | Edge policy | (a) scales with total RPS; (d) the only internet-facing service, so it terminates untrusted input | **Separate** |
| payment-service | Payment lifecycle (payments, refunds, payouts) | Owns the money-critical state machine and the saga | **Separate**. Payouts and refunds stay **inside** it (same aggregate rules, same team); splitting them would create a distributed transaction for no gain |
| fraud-service | Risk decision | (a) CPU-bound scoring, ML dependencies, different release cadence (rules change daily); (b) must be degradable without taking payments down | **Separate** |
| ledger-service | Accounting | (c) strongest consistency, append-only, 7-year retention, audit/compliance scope; the smallest possible change surface | **Separate** |
| merchant-service | Merchant identity and configuration | (d) holds API key and webhook secrets; low traffic. **Weakest boundary**: could be a module of a "platform" monolith. Kept separate to keep secrets out of high-traffic services' memory and blast radius | **Separate** (security) |
| notification-service | Outbound webhooks | (a) 7.5k/s of slow, untrusted outbound HTTP; (b) a merchant's dead endpoint must never back-pressure payments | **Separate** |
| analytics-ingestor | Analytics write side | (a) throughput-bound Kafka consumer | **Separate deployable, shared codebase** with analytics-api (one Gradle module family sharing the ClickHouse schema library). Two deployables so dashboard query spikes can't starve ingestion and break the freshness target |
| analytics-api | Analytics read side + live feed | (a) query-bound, long-lived SSE connections | (see above) |
| dashboard-web | UI | Static assets on a CDN | **Separate** (not a service) |

**What we deliberately did not create:** a separate payout-service, refund-service, review/case-management service, or config service. Each would add a network hop and a consistency seam without satisfying (a)–(d). If the board prefers fewer deployables, the first merge candidate is **merchant-service + notification-service → "merchant-platform"**. It costs us the security separation above.

## 4. Payment creation: the critical path

```mermaid
sequenceDiagram
  autonumber
  participant M as Merchant backend
  participant G as api-gateway
  participant R as redis-core
  participant P as payment-service
  participant F as fraud-service
  participant A as Acquirer (simulator)
  participant DB as Postgres (payments)
  participant K as Kafka (via CDC)

  M->>G: POST /v1/payments (HMAC signature, Idempotency-Key)
  G->>R: token bucket (Lua) for API key
  G->>P: forward (merchant id from verified key, trace id)
  P->>R: SET idem:{m}:{key} IN_PROGRESS NX EX 86400
  P->>F: POST /internal/v1/scores (150 ms timeout, circuit breaker)
  F-->>P: APPROVE score=12 (p99 < 100 ms)
  P->>DB: INSERT payment status=AUTHORIZING (write-ahead record, commit)
  P->>A: authorise(token, amount, request id = payment id)
  A-->>P: AUTHORISED
  P->>DB: BEGIN; UPDATE payment → AUTHORIZED (version check); INSERT outbox(PaymentAuthorized); COMMIT
  P->>R: idem → COMPLETED (payment id, status, request hash)
  P-->>G: 201 Created
  G-->>M: 201 Created
  DB--)K: Debezium publishes PaymentAuthorized (async)
  Note over K: ledger-service posts the journal entry,<br/>notification-service sends the webhook,<br/>analytics-ingestor writes ClickHouse
```

Detailed sequence diagrams (fraud decline, failure with compensation, webhook retry) ship with the contracts in Phase 2.

### Latency budget for `POST /v1/payments` (p99 target 300 ms)

| Step | p99 budget |
| --- | --- |
| Load balancer + TLS | 10 ms |
| Gateway: HMAC verify (cached key), rate limit (1 Redis call), routing | 10 ms |
| payment-service: validation, idempotency claim (1 Redis call), merchant config (in-memory cache) | 8 ms |
| Fraud scoring (timeout 150 ms; fallback policy on timeout) | 100 ms |
| Write-ahead commit (`AUTHORIZING` row; synchronous standby in a second AZ) | 10 ms |
| Acquirer authorisation (simulator; **real acquirer time excluded from the SLO**, A6) | 120 ms |
| Final commit (status + outbox) | 10 ms |
| Response serialisation and return | 5 ms |
| **Sum of p99s** (an upper bound: p99s don't add) | **273 ms** |

Why the write-ahead record: if the process dies after the acquirer authorises but before our final commit, money is held and we'd have no trace of it. With an `AUTHORIZING` row committed first, a recovery job finds payments stuck in that state for more than 30 s and asks the acquirer for the outcome by payment id (which is also the acquirer idempotency key). The cost is one extra commit (+10 ms); this is how we meet N6 and N7.

## 5. Saga overview (details in ADR-0003)

**Hybrid: orchestration where a decision is needed, choreography where downstream services only react.** payment-service orchestrates the steps that decide the payment's outcome; its state machine is the single place that knows where a payment is. Ledger, notifications and analytics react to its events and can't change the outcome, so they don't need an orchestrator. The one exception is a ledger *rejection*, which the orchestrator compensates.

| Step | Mode | On failure |
| --- | --- | --- |
| 1. Fraud check | Synchronous REST | Timeout/circuit open → merchant's fallback policy (allow under threshold / decline / review) |
| 2. Write-ahead record | Local commit (`AUTHORIZING`) | Commit fails → 5xx before any money moves; idempotency key released for retry |
| 3. Authorise at acquirer | Synchronous, payment id as acquirer idempotency key | Decline → `DECLINED` (terminal). Timeout → stays `AUTHORIZING` → recovery job queries the acquirer by payment id; never blind-retried |
| 4. Record outcome + emit event | Local transaction + outbox | Commit fails → recovery job finishes it from the acquirer's answer (same path as 3) |
| 5. Ledger posting | Event-driven (`PaymentAuthorized`/`Captured`), idempotent consumer | Retried with backoff. A permanent business rejection (e.g. merchant frozen) emits `LedgerPostingRejected` → orchestrator compensates: void/refund at acquirer, payment → `REVERSED` |
| 6. Webhook | Event-driven; at-least-once | Retries up to 72 h, then DLQ + endpoint disabled + merchant alert. Never affects payment state |

## 6. Consistency and CAP choices per component

| Component | Choice | During a network partition | Why |
| --- | --- | --- | --- |
| payment-service Postgres | **CP**, synchronous standby in a second AZ | Writes stop rather than diverge | Zero lost payments (N6) |
| ledger-service Postgres | **CP**, serialisable for fund reservations | Writes stop | Money must never be double-spent |
| Kafka | **CP** (`acks=all`, `min.insync.replicas=2`, no unclean leader election) | Producers block or fail when ISR < 2 | No acknowledged event may be lost |
| redis-core | **AP** (async replication; failover can lose last writes) | Stays available | Every Redis-backed guarantee has a database backstop (ADR-0008, ADR-0009) |
| redis-fraud | **AP** | Stays available | Features are statistical; a missed increment slightly weakens one score |
| ClickHouse | **AP**, eventually consistent replicas | Serves possibly stale data | Analytics freshness target is 10 s; correctness comes from re-ingesting Kafka |
| Merchant balance (ledger projection) | Eventually consistent (seconds) for display; **strongly consistent** for payout reservation | — | Display can lag; spending money cannot |
| Dashboard live feed | Eventually consistent, at-most-once to the browser | — | Gaps are filled by the next query |

## 7. Disaster recovery summary (full analysis in ADR-0018)

| Scenario | RPO | RTO | Mechanism |
| --- | --- | --- | --- |
| Pod / node failure | 0 | seconds | Kubernetes rescheduling, ≥ 2 replicas per service |
| Availability-zone failure | **0** | < 2 min | Synchronous Postgres standby; Kafka RF 3 across AZs; Redis replicas |
| Region failure | **≤ 60 s** | **≤ 30 min** | Warm standby region: async Postgres replicas, MirrorMaker 2, manual failover decision. Lost-window payments are recovered from acquirer reconciliation files |
| Data corruption / bad deploy | Point in time | 1–4 h | Postgres PITR from WAL archive; Kafka replay; ClickHouse rebuild from Kafka/archives |

**What we give up:** a region loss can lose up to 60 s of payments *in our database*. Avoiding that needs synchronous cross-region commits (+30–100 ms per payment), which breaks the 300 ms p99. The acquirer is the second system of record for authorisations, so reconciliation can re-create those payments.
