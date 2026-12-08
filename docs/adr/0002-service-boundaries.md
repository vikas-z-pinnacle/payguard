# ADR-0002: Eight backend services, with payouts and refunds inside payment-service

- **Status:** Accepted
- **Date:** 2026-12-04

## Context
The brief proposes 8 backend services plus a web app, and asks us to justify each boundary or merge it. A microservice boundary costs a network hop (latency, partial failure), a consistency seam (no shared transactions), and operational overhead (deploys, dashboards, on-call). A modular monolith is cheaper when those costs aren't paid back.

We apply a test: a boundary is justified only if it gives at least one of:
- **(a)** a materially different scaling profile;
- **(b)** a different blast radius or degradation need;
- **(c)** a different consistency or compliance regime;
- **(d)** a different security sensitivity.

## Options considered

| Option | Pros | Cons |
| --- | --- | --- |
| A. Modular monolith (one deployable, strict modules) | One transaction scope, simplest ops, fastest for a small team | Fraud CPU load, webhook egress and analytics queries share one runtime; a webhook storm or ML dependency issue can take down payments; secrets and the ledger share memory with internet-facing code |
| B. The 8 proposed services | Isolation where the requirements demand it | More moving parts; the saga replaces local transactions |
| C. Finer split (separate payout, refund, review, config services) | Smaller services | Payment, refund and payout share aggregate invariants (refund ≤ captured amount, payout ≤ available balance), so splitting them creates distributed transactions without any of (a)–(d) |

## Decision
**Option B**, with these refinements (justification per service in [03-architecture.md §3](../03-architecture.md)):

- **Refunds and payouts live in payment-service**, not separate services.
- **analytics-ingestor and analytics-api are two deployables built from one module family** sharing a ClickHouse schema library, so ingestion can't be starved by dashboard queries.
- **merchant-service is the weakest boundary.** It stays separate only for (d): API-key and webhook secrets stay out of high-traffic services. It is the first merge candidate (with notification-service) if the board wants fewer deployables.

## Consequences
- Positive: fraud, webhooks and analytics can each fail or saturate without stopping payment creation; the ledger has a minimal change surface for audit.
- Negative: payment → ledger consistency is eventual (seconds) and needs the outbox + idempotent consumers (ADR-0005, ADR-0006). Eight services need eight sets of dashboards and alerts.
- **Gave up:** single-transaction simplicity between payment and ledger.

## Revisit when
- The team is smaller than ~6 engineers: merge merchant + notification first.
- Profiling shows the payment → fraud hop costs more than ~10% of the latency budget: consider embedding the rules engine as a library in payment-service with the ML model remote.
