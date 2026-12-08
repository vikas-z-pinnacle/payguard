# ADR-0003: Hybrid saga: orchestrate the decision path, choreograph the reactions

- **Status:** Accepted
- **Date:** 2026-12-04

## Context
A payment spans fraud check → acquirer authorisation → ledger posting → merchant notification, across services with separate databases. The merchant expects a **synchronous** answer (`201` with `AUTHORIZED` or `DECLINED`) within **300 ms p99**. Fraud scoring alone has a 100 ms budget.

The brief asks for a saga, either orchestration or choreography, and a justification.

## Options considered

| Option | Pros | Cons |
| --- | --- | --- |
| A. Pure choreography over Kafka (payment emits `PaymentRequested`, fraud reacts, emits `FraudDecided`, …) | Loose coupling; each service independent | The merchant's synchronous answer would wait on 2–4 Kafka round trips (each ~5–20 ms p50 but **50–200 ms p99** under load or rebalances) plus consumer lag, which breaks the 300 ms p99. The flow is implicit and spread across services, so "where is payment X stuck?" has no single answer. Compensation logic is scattered |
| B. Pure orchestration with async commands for every step (Kafka request/reply) | Explicit state machine | Same latency problem for the synchronous steps; request/reply over Kafka needs correlation and reply topics for no benefit |
| C. **Hybrid**: payment-service orchestrates the steps that decide the outcome synchronously (fraud via REST, acquirer), persists a write-ahead record, then emits events; ledger, notifications and analytics react (choreography). Only a ledger rejection flows back as a compensation trigger | Meets the latency budget; one owner of payment state; downstream services stay decoupled | payment-service depends on fraud-service's availability (mitigated by fallback policy); two interaction styles to understand |

## Decision
**Option C.**

- **Orchestrator:** payment-service. Persisted states: `CREATED → AUTHORIZING → AUTHORIZED | DECLINED | FAILED → CAPTURED → PARTIALLY_REFUNDED | REFUNDED`, plus `CANCELED`, `REVERSED` and `REQUIRES_REVIEW` (exact transitions defined in Phase 2).
- **Synchronous steps:** fraud scoring (REST, 150 ms timeout, circuit breaker, per-merchant fallback policy) and acquirer authorisation (payment id = acquirer idempotency key).
- **Write-ahead:** an `AUTHORIZING` row is committed **before** the acquirer call. A recovery job resolves rows stuck > 30 s by querying the acquirer.
- **Events after commit** via the transactional outbox (ADR-0005). Ledger and notification consume them idempotently.
- **Compensation:** `LedgerPostingRejected` (rare, business rule) → orchestrator voids or refunds at the acquirer and moves the payment to `REVERSED`. The ledger never deletes; it appends reversing entries.
- **Fraud fallback policy** (per merchant, default shown): if fraud-service times out or the circuit is open, **approve amounts ≤ 200.00** in the merchant's currency, mark them `unscored` for asynchronous re-scoring, and decline above the threshold. Merchants can choose `allow_all`, `decline_all` or `threshold`.

## Consequences
- Positive: the synchronous path is ~273 ms p99 by budget; payment status lives in one table; compensations live in one service.
- Negative: fraud-service availability affects approval rates (not payment-API availability, thanks to the fallback). Unscored approvals carry some fraud risk, bounded by the threshold and re-scored within minutes.
- **Gave up:** fully event-driven decoupling for the fraud step, and with it the ability to scale fraud scoring by queueing; it must scale for peak synchronously.

## Revisit when
- Acquirer latency must be included in the SLO (requirements question 2): authorisation becomes asynchronous (`202 processing` + webhook), and the orchestrator moves to async commands (option B).
