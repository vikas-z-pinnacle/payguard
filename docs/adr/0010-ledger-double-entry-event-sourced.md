# ADR-0010: Double-entry ledger, event-sourced; event sourcing nowhere else

- **Status:** Accepted
- **Date:** 2026-12-04

## Context
The ledger records every money movement: payment captured, fee taken, refund, payout reserved, paid or failed. It must be:
- always balanced (debits = credits);
- immutable (auditors must see every correction as a new entry);
- able to answer "what was the balance at time T";
- **strongly consistent** where money leaves (a payout must never exceed the available balance).

Volume: ~155M lines/day, ~15.5k lines/s at peak (capacity §2).

The brief asks for event sourcing "for the ledger only", with justification.

## Options considered

| Option | Pros | Cons |
| --- | --- | --- |
| A. Mutable balances table updated per transaction, plus a history table | Fast balance reads | Every posting updates hot rows: the platform fee account would take ~5,000 updates/s on **one row** (lock contention); history and balance can drift |
| B. **Event-sourced journal** (append-only entries are the source of truth; balances are projections and snapshots) | Natural fit for accounting (a journal *is* an event log); audit and as-of queries for free; no hot-row updates on the write path | Balance reads need snapshot + delta; projection lag must be managed |
| C. Event sourcing for payments and other services too | Uniform style | Payment state is read on every API call; event sourcing would add projections, snapshots and replay complexity there **with no requirement that needs it**. Payment history is already captured by outbox events and the attempts table |

## Decision
**Option B for the ledger only.** Option C is rejected: the payment state machine stays a regular aggregate with optimistic locking.

**Model**
- `journal_entries` (one per business event): `id`, `merchant_id`, `source_type` + `source_id` (e.g. `payment`, `pay_01H…`), `posting_type` (`capture`, `refund`, `payout_reserve`, …), `occurred_at`. Constraint: `UNIQUE (source_id, posting_type)` (idempotency).
- `journal_lines` (≥ 2 per entry): `account_id`, `direction` (debit/credit), `amount_minor`, `currency`.
- **Balance invariant:** checked in the domain, again by a deferred constraint trigger at commit (per entry and currency: Σ debits = Σ credits), and continuously by a reconciliation job (global sum per currency = 0).
- **Append-only:** the application role has no `UPDATE` or `DELETE` grants on journal tables, and a trigger rejects them anyway. Corrections are **reversing entries**.
- Accounts per merchant and currency: `pending`, `available`, `reserved` (payouts), `refunds_payable`; platform accounts: `fees_revenue`, `acquirer_receivable`, `payouts_in_transit`.

**Balances (avoiding hot rows)**
- `balance_snapshots(account_id, as_of, balance)` written daily (and on demand).
- **Display balance** = snapshot + Σ lines since the snapshot, served from an async projection (lag seconds).
- **Payout reservation** (the one strongly consistent read):
  1. Take a row lock on the merchant's `ledger_accounts` row (`SELECT … FOR UPDATE`: a *per-merchant* lock at payout frequency, minutes apart, not a hot spot).
  2. Compute snapshot + delta.
  3. Insert the reservation entry, then commit.
  A database lock in one service, not a distributed lock (ADR-0008).
- **Platform accounts are never locked**: their balances are computed by aggregation and snapshots only.

**Throughput:** consumers post in batches (~250 entries per transaction), consuming `payments.payment.events.v1` (48 partitions, key `payment_id`).

**Tamper evidence:** a daily job computes a hash chain over each day's entries (`hash(day_n) = SHA-256(hash(day_n-1) ‖ ordered entry digests)`) and stores it in WORM object storage. Any later modification breaks verification. A per-entry hash chain would serialise all writes; we gave that up for throughput.

**Retention:** 90 days hot in Postgres (monthly partitions), then exported to Parquet in object storage with a 7-year compliance lock (A11), and queryable from ClickHouse/archive tooling.

## Consequences
- Positive: no hot-row contention; audit trail by construction; as-of balances; idempotent postings.
- Negative: merchant display balances lag by seconds; snapshots and projections are extra jobs to monitor (ledger-mismatch runbook, Phase 7).
- **Gave up:** O(1) balance reads from a single mutable row, and per-entry hash chaining.
