# ADR-0011: ClickHouse via an external ingestor; MergeTree design for sub-2-second analytics

- **Status:** Accepted (shard routing superseded by ADR-0023)
- **Date:** 2026-12-04

## Context
The dashboard needs live and historical analytics over 1B+ rows in < 2 s (N5), fed from Kafka within 10 s (N9). Volume is ~375M rows/day and ~37k rows/s at peak (capacity §5). ClickHouse is mandated as the OLAP store and must never be used for OLTP.

## Options considered: getting data in

| Option | Pros | Cons |
| --- | --- | --- |
| A. ClickHouse **Kafka table engine** + materialized views | No extra service; low latency | Consumption runs inside ClickHouse: limited error handling (a bad message can stall a partition or be skipped silently depending on settings), no DLQ, schema-registry evolution handled in CH formats; scaling ingestion means scaling ClickHouse; harder to test and observe |
| B. Kafka Connect ClickHouse sink | Off-the-shelf | Another connector to operate with our own transforms; exactly-once/dedup behaviour tied to connector internals |
| C. **External ingestor service** (Java, ours) | Full control of batching, Avro evolution, DLT routing, metrics, back-pressure (pause partitions when CH is slow); deterministic deduplication tokens; unit and Testcontainers-testable | One more service to own |

## Decision: ingestion
**Option C (analytics-ingestor).**
- Consume the payment, fraud, ledger and webhook topics. Flush a batch at **100k rows or 1 s**, whichever comes first, which keeps ≈ 1 insert/s per table per shard.
- **Shard routing in the ingestor:** `shard = cityHash64(payment_id) % shards`, inserting into each shard's local `Replicated*` table.
  - Hashing by payment (not merchant) spreads the largest merchant across all shards, so its queries run in parallel.
  - Deterministic routing means a retried batch lands on the same shard.
- **Deduplication:**
  - Each insert carries `insert_deduplication_token = topic-partition-firstOffset-lastOffset-shard`. A retried insert after a timeout is skipped by ClickHouse's replicated deduplication window.
  - `deduplicate_blocks_in_dependent_materialized_views = 1`, so a retry doesn't double-count aggregates.
  - Offsets are committed to Kafka only **after** all shards acknowledge the batch.
- Unparseable or invalid rows go to the topic's `.dlt`; ClickHouse unavailability pauses partitions (back-pressure), never drops data.

## Decision: table design (DDL in Phase 2)

| Table | Engine | ORDER BY | PARTITION BY | TTL |
| --- | --- | --- | --- | --- |
| `payment_events` (immutable facts, one row per lifecycle event) | `ReplicatedMergeTree` | `(merchant_id, occurred_at, payment_id)` | `toYYYYMM(occurred_at)` | Move to cold (object-storage) volume after 30 days; delete after 13 months |
| `payments_latest` (current state per payment) | `ReplicatedReplacingMergeTree(version)` | `(merchant_id, payment_id)` | `toYYYYMM(created_at)` | 13 months |
| `fraud_decisions` | `ReplicatedMergeTree` | `(merchant_id, decided_at, payment_id)` | `toYYYYMM(decided_at)` | 13 months |
| `webhook_deliveries` | `ReplicatedMergeTree` | `(merchant_id, attempted_at)` | `toYYYYMM(attempted_at)` | 90 days |
| `merchant_minute_stats` (MV target) | `ReplicatedAggregatingMergeTree` | `(merchant_id, minute, currency, status, country, card_brand, device_type)` | `toYYYYMM(minute)` | 13 months |
| `merchant_hour_stats` (rolled up from minute) | `ReplicatedAggregatingMergeTree` | `(merchant_id, hour, …)` | `toYYYYMM(hour)` | 5 years |
| `platform_minute_stats` (ops view, no merchant dimension) | `ReplicatedAggregatingMergeTree` | `(minute, currency, status, country, card_brand)` | `toYYYYMM(minute)` | 5 years |

**Rationale**
- `merchant_id` leads every ORDER BY because **every merchant-facing query filters by merchant**: the primary index skips other tenants' data entirely. Time comes second for range scans.
- Monthly partitions: few enough parts to merge well, and they match retention and archive operations. Daily partitions would create ~400 partitions per table per year, which is too many.
- `LowCardinality(String)` for status, currency, country, card brand, device type, event type: dictionary-encoded, 5–10× smaller and faster group-bys. We use it instead of `Enum8` so new values don't need DDL.
- Codecs: `Delta, ZSTD(3)` on timestamps; `T64, ZSTD(1)` on amounts; `ZSTD(3)` default elsewhere.
- **Three rollup levels**, because platform-wide 30-day charts over the minute table would still read ~20k merchants × 43k minutes. The hour and platform-minute tables cut that by ~60× and ~20,000×.
- `payments_latest` (ReplacingMergeTree) is for "current status" lists. Queries use `FINAL` (parallelised in current ClickHouse, scoped by the merchant prefix) or `argMax`. `payment_events` serves time-series questions.

**Tenant isolation in ClickHouse:** analytics-api builds every query with a mandatory `merchant_id` predicate *and* a ClickHouse row policy keyed on a per-query custom setting as defence in depth (exact mechanism verified in Phase 4; fallback: one ClickHouse user per role with the predicate enforced in the query builder plus ArchUnit-style tests).

## Consequences
- Positive: predictable ingestion with DLT and back-pressure; retries never double-count; per-merchant queries touch a small fraction of data.
- Negative: we own an ingestion service; ingestor-side shard routing must change if the cluster is resharded (re-ingest from Kafka/archives).
- **Gave up:** the near-zero-code setup of the Kafka engine.
