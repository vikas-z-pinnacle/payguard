# ADR-0009: Idempotency at four layers; Redis is the fast path, Postgres is the guarantee

- **Status:** Accepted (TTL strategy superseded by ADR-0022 §2)
- **Date:** 2026-12-04

## Context
"Zero duplicate charges" (N7). Duplicates arise from merchant retries after timeouts, gateway or client retries, our own crashes mid-request, acquirer timeouts, and at-least-once Kafka delivery. Redis alone can't guarantee uniqueness: async replication means a failover can lose a just-written key (ADR-0008).

## Options considered

| Option | Pros | Cons |
| --- | --- | --- |
| A. Redis only | Fast | A failover loses keys → a retry within that window could charge twice |
| B. Postgres only (unique constraint) | Correct | The duplicate is detected only at insert, *after* fraud scoring; replays and concurrent duplicates hit the busiest database |
| C. **Redis fast path + Postgres unique constraint as the guarantee**, plus acquirer-level and consumer-level idempotency | Fast common case; correct worst case | More moving parts; two stores to keep consistent |

## Decision
**Option C**, across four layers.

**1. API layer (merchant → PayGuard)**
- `Idempotency-Key` header **required** on every `POST` (payments, captures, refunds, payouts). Scope: `(merchant_id, key)`.
- **Request fingerprint** = SHA-256 of method + path + canonical JSON body. Same key with a different fingerprint → `422` (`idempotency_key_reused`, RFC 7807 problem).
- Redis flow: `SET idem:{m}:{key} {state=IN_PROGRESS, fp} NX PX 30000` (a 30 s lease, so a crashed request doesn't block retries forever).
  - **Key already exists, `IN_PROGRESS`** → `409` + `Retry-After: 1`.
  - **Key already exists, `COMPLETED`** → replay: load the resource by the stored id and return the original status code and body shape.
  - **On completion** → overwrite with `{state=COMPLETED, resource_id, http_status, fp}`, TTL 24 h.
- **Postgres guarantee:** `UNIQUE (merchant_id, idempotency_key)` on payments/refunds/payouts. The write-ahead `AUTHORIZING` insert (ADR-0003) carries the key, so a duplicate that slipped past Redis fails at insert, *before* the acquirer is called. The handler then loads the existing row and continues as a replay.

**2. Acquirer layer:** the PayGuard payment id is sent as the acquirer's idempotency/reference id. A timeout is resolved by querying that id, never by re-authorising with a new one.

**3. Event layer:** consumers record `event_id` in an inbox table (ledger, notification) in the same transaction as the side effect, or use natural unique keys (ledger: `(source_id, posting_type)`). ClickHouse uses insert deduplication tokens.

**4. Webhook layer:** each webhook carries a stable `event_id`. The contract tells merchants to deduplicate on it (at-least-once delivery).

**TTL strategy:**
- Redis records live 24 h: replays within 24 h are cheap.
- The Postgres uniqueness lives as long as the row is hot (180 days).
- Merchants must use unique keys (UUIDs). Reusing a key within 180 days returns the original resource rather than creating a new one; this is documented in the API reference.

## Consequences
- Positive: duplicates are rejected before money moves in every failure mode we could enumerate, including Redis failover and our own crashes.
- Negative: the `IN_PROGRESS` 409 surfaces to merchants who retry too eagerly (documented, with `Retry-After`); one extra Redis round trip per write request (~1–2 ms).
- **Gave up:** allowing merchants to reuse idempotency keys after 24 h (Stripe allows it); we chose the stricter, simpler 180-day rule.
