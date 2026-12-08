# ADR-0022: Corrections found while writing the contracts

- **Status:** Accepted. Supersedes the *TTL strategy* section of ADR-0009 and refines ADR-0004 (partition key) and ADR-0010 (balance watermark).
- **Date:** 2026-12-05

## Context
Turning Phase 1 decisions into executable schemas (and running them against PostgreSQL, ClickHouse and Redis) exposed six problems. Each was found by a failing check or a schema that could not be expressed. They are recorded here, rather than edited into the accepted ADRs, so reviewers can see what changed and why.

## Decisions

### 1. Partition OLTP tables by UUIDv7 range, not by `created_at`
**Problem:** a partitioned table's primary key and unique constraints must include the partition key. Partitioning `payments` by `created_at` forces `PRIMARY KEY (id, created_at)`, and `GET /payments/{id}` would probe every partition.

**Decision:**
- IDs are UUIDv7 (48-bit millisecond timestamp prefix), and tables are `PARTITION BY RANGE (id)` with monthly (or daily) bounds computed from timestamps (`uuidv7_floor()`).
- The primary key stays `(id)`, a lookup by ID touches exactly one partition (verified: `payments_test.sql` test 7), and retention still drops whole months.

**Gave up:** partitioning by an arbitrary business date. Partition placement is fixed by ID creation time.

### 2. Idempotency keys live in their own table, with 7-day database retention
**Problem:** `UNIQUE (merchant_id, idempotency_key)` can't be enforced on the partitioned `payments` table (point 1). A separate table holding 180 days of keys would be ~11 billion rows.

**Decision:**
- A dedicated, **unpartitioned** `idempotency_keys` table with `PRIMARY KEY (merchant_id, idempotency_key)`.
- It is written in the same transaction as the write-ahead row.
- Rows are purged after **7 days** by a batched job (~700 deletes/s on average; the table steadies at ~430M rows, ~45 GB).
- Redis keeps its 24 h fast path.

**Supersedes ADR-0009's TTL strategy:** keys are guaranteed unique for 7 days (not 180). The API documents "unique for at least 7 days". This is still far beyond any realistic retry window, and much stricter than the common 24 h industry practice.

### 3. Deterministic UUIDv7 ids make replays collide on the primary key
**Problem:** the ledger's `UNIQUE (source_id, posting_type)` (idempotent postings) and notification-service's one delivery per `(event, endpoint)` hit the same partitioned-uniqueness limit as point 2.

**Decision:**
- `id = uuidv7_derived(source, discriminator)`: take the source UUIDv7's timestamp and replace the random bits with a hash of `(source, discriminator)`.
- A replayed event computes the same ID, so the primary key rejects the duplicate. A `CHECK (id = uuidv7_derived(...))` stops anyone inserting non-derived IDs.
- The Java implementation (Phase 3) must be byte-identical; a shared test vector will enforce it.

**Gave up:** uniform ID randomness. 74 bits of hash per millisecond keeps collision probability negligible.

### 4. Ledger balance watermark is posting time, not entry id
**Problem:** derived entry IDs (point 3) carry the *source's* creation time. A capture posted days after its payment was created gets an "old" entry ID. A balance computed as "snapshot + entries with id > watermark" would **silently omit it**.

**Decision:**
- Every journal line gets `posted_at` (when it was written).
- Snapshots are taken at a cutoff `as_of` at least 5 minutes in the past (enforced by a CHECK). Ledger transactions are capped at seconds, so nothing can commit behind it.
- Balance = snapshot + lines with `posted_at > as_of`.
- Verified by `ledger_test.sql` test 6, which counts a late capture of a 25-day-old payment.

### 5. Card attributes come only from vault-signed metadata
**Problem:**
- Fraud velocity rules key on the card fingerprint.
- If the merchant's request supplied brand, BIN, last 4 and fingerprint, a compromised or careless integration could send a fresh fingerprint every time and never trip a velocity limit.
- Fetching metadata from the vault server-side would add a network hop (~20–50 ms) to the critical path.

**Decision:**
- The request carries the vault `token` plus the vault-signed `token_metadata` (JWS).
- payment-service verifies the signature locally with the vault's public key (< 1 ms), so attributes can't be forged and no hop is added.
- If a vault provider can't sign metadata, the fallback is a server-side lookup cached per token in redis-core. That would cost latency on a token's first use.

### 6. ClickHouse rollup tables need their own deduplication window
**Problem:**
- `verify-clickhouse.sh` showed a retried ingestion batch was deduplicated in `payment_events` but **counted twice** in every materialized-view rollup (revenue doubled).
- On non-replicated or self-managed MergeTree, MV output is deduplicated only if each **target** table has a deduplication window.

**Decision:**
- Every MV target carries `non_replicated_deduplication_window`.
- The ingestor always sends `insert_deduplication_token` together with `deduplicate_blocks_in_dependent_materialized_views = 1`.
- The verification script keeps this as a regression test.

## Consequences
- Positive: each guarantee (no duplicate payment, posting or delivery; correct balances; no double-counted revenue; unforgeable card attributes) is enforced by the database or a signature, and covered by an automated check.
- Negative: two helper SQL functions with a Java twin to keep in sync; a purge job for idempotency keys; a vault-capability requirement (signed metadata).
