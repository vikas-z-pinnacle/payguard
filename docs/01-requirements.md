# 01 — Requirements and Assumptions

PayGuard is a multi-tenant payments platform: merchants create payments, refunds and payouts over a REST API; every payment is fraud-scored in real time; merchants and internal operations staff analyse traffic in a React dashboard.

## 1. Functional requirements

| ID | Requirement |
| --- | --- |
| F1 | Merchants create, confirm, capture, cancel and read **payments** (card-not-present) via REST. |
| F2 | Merchants create full or partial **refunds** against captured payments. |
| F3 | Merchants request **payouts** of their available balance to a registered bank account. |
| F4 | Every payment is **fraud-scored** before authorisation: rules + velocity features + pluggable ML score → `APPROVE`, `REVIEW` or `DECLINE`. |
| F5 | Every money movement is recorded in a **double-entry ledger** that is append-only and always balanced. |
| F6 | Merchants receive **webhooks** for lifecycle events, signed and retried until acknowledged or expired. |
| F7 | **Merchant onboarding**: create merchant, manage API keys (create, rotate, revoke), webhook endpoints, fraud policy. |
| F8 | **Dashboard**: live transaction feed, fraud alerts, revenue charts, success/decline rates, geo and device breakdown, settings. |
| F9 | **Ops users** see all merchants; **merchant users** see only their own merchant (tenant). |
| F10 | Every request with side effects is **idempotent** via the `Idempotency-Key` header. |

## 2. Non-functional requirements (targets from the brief)

| ID | Target | How we measure it |
| --- | --- | --- |
| N1 | **5,000 payment requests/s peak**, **50M payments/day** | Load test (k6) at 5,000 creates/s for 30 min with the full mix of other traffic |
| N2 | **99.95%** monthly availability of the payment API (21.9 min error budget/month) | SLI: share of `POST /v1/payments*` that return non-5xx, measured at the load balancer |
| N3 | **p99 < 300 ms** payment creation | Gateway-to-response latency, **excluding external acquirer time** (see A6) |
| N4 | **p99 < 100 ms** fraud scoring | Measured inside fraud-service and at the caller |
| N5 | **Analytics over 1B+ rows in < 2 s** (p95) | Benchmark queries on a 1B-row dataset |
| N6 | **Zero lost payments** | Every 2xx response is durably committed before the response is sent; reconciliation proves it |
| N7 | **Zero duplicate charges** | Idempotency at three layers: API key, database constraint, acquirer request ID |

Derived targets (our proposal; accepted unless the board objects):

| ID | Target |
| --- | --- |
| N8 | Webhook first delivery attempt within **10 s p99** of the event |
| N9 | Analytics freshness: event queryable in ClickHouse within **10 s p95** |
| N10 | Ledger invariant: sum of debits = sum of credits for every journal entry, checked continuously; **0 tolerated violations** |
| N11 | RPO **0** for an availability-zone failure; RPO **≤ 60 s**, RTO **≤ 30 min** for a full region loss (see ADR-0018) |

## 3. Assumptions

Each assumption is explicit so the board can challenge it. Numbers marked *(assumed)* drive the capacity plan.

| ID | Assumption |
| --- | --- |
| A1 | Daily volume 50M payments; **peak 5,000 creates/s** = 8.6× the 579/s average (flash sales, festival peaks). *(given)* |
| A2 | Read traffic: `GET /payments/{id}` ≈ 1× creates at peak (webhooks are the recommended integration, so polling is limited). Refunds 3% of payments. Payouts are batched daily per merchant. *(assumed)* |
| A3 | ~20,000 active merchants. The **largest merchant can produce 20% of traffic** (1,000 creates/s). Design must avoid per-merchant hot spots. *(assumed)* |
| A4 | Average 5 Kafka events per payment across topics; 1.5 webhook deliveries per payment. *(assumed)* |
| A5 | **PayGuard never receives raw card numbers (PAN) or CVV.** Card data is tokenised client-side by a PCI-DSS Level 1 vault; we receive a token, BIN, last 4, expiry month/year, and a card **fingerprint** (keyed hash of the PAN, stable per card). See ADR-0013. *(assumed — biggest scope lever)* |
| A6 | Authorisation with card networks goes through an **acquirer/processor connector**. We ship a simulator (configurable latency and outcomes). Real acquirer latency (often 200–800 ms) is **outside our control and excluded from N3**; it gets its own SLI. *(assumed)* |
| A7 | Default capture mode is automatic (authorise + capture). 20% of merchants use manual capture. *(assumed)* |
| A8 | Reference deployment is **AWS, one primary region with 3 availability zones** plus a warm-standby DR region. The design is cloud-portable (Kubernetes, open-source data stores). *(assumed)* |
| A9 | Dashboard: up to 2,000 concurrent users and 2,000 live-feed connections; analytics query rate 50/s average, 200/s peak. *(assumed)* |
| A10 | Data residency is not required at launch. GDPR applies (EU cardholders and merchants). *(assumed)* |
| A11 | Financial records (ledger) are retained for **7 years**; payment OLTP rows for **180 days hot** (refund/chargeback window), then archived. *(assumed)* |
| A12 | Currencies: multi-currency amounts stored in minor units; **no FX conversion** in v1 (settlement in the payment currency). *(assumed)* |

## 4. Out of scope for v1 (stated so nobody assumes otherwise)

- Card vault / tokenisation service itself (we integrate with one; A5).
- Real card-network connectivity, 3-D Secure challenge flows, disputes/chargeback workflow (data model leaves room).
- FX, multi-entity accounting, tax.
- ML model training pipeline. We provide the scoring **interface**, feature logging for training, and a reference model adapter.
- Multi-region active-active (designed against in ADR-0018).

## 5. Questions worth confirming (defaults applied until answered)

1. **Card data scope (A5).** Default: PayGuard stays out of the cardholder-data environment by receiving vault tokens only. If PayGuard must accept raw PAN, we add a tokenisation service inside a segmented PCI zone. That changes ADR-0013 and adds one service.
2. **SLO measurement (A6).** Default: the 300 ms p99 excludes the external acquirer's time. If it must include it, authorisation has to become asynchronous (respond `processing`, finish via webhook), which changes the API contract.
3. **Ops access to merchant data.** Default: ops users see every tenant, with every cross-tenant read audit-logged. If ops must request per-merchant access (break-glass), we add an approval flow.
