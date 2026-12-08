# ADR-0025: Analytics pipeline: replay-safe ingestion, scoped reads, live-feed back-pressure

- **Status:** Accepted. Refines ADR-0011 (ingestion and tenant isolation) and ADR-0012 (live feed).
- **Date:** 2026-12-05

## Context
Phase 4 built analytics-ingestor and analytics-api against real Kafka, ClickHouse 25.8 (the production migrations, row policies and roles) and Redis. Two parts of the earlier design were incomplete when tested.

## Decisions

### 1. Ingestion is exactly-once in effect: per-partition blocks plus a replay intent
ADR-0011 relied on `insert_deduplication_token = topic-partition-firstOffset-lastOffset` alone.

**The gap:**
- That token only deduplicates a retry of the *same* block.
- After a crash between the ClickHouse insert and the offset commit, the next owner re-polls from the committed offset. Its batch usually has different boundaries, so it gets a different token, and the rows are written again, rollups included.

**The fix (`IngestLoop`):**
1. Blocks are cut **per partition**: at `max-block-rows` (20k), or when the oldest buffered record is `max-block-wait` (2 s) old.
2. Before inserting, the block's range is committed to Kafka as an **intent**. The offset stays at the block start, with metadata `pg-pending:<last offset>`.
3. Each table insert carries the block's token, with `deduplicate_blocks_in_dependent_materialized_views=1`.
4. The offset after the block is committed.

A new owner that finds an intent rebuilds exactly that block (same records, same token), so ClickHouse skips it. No extra store is needed: the intent lives in the consumer group's own offset metadata.

**Tests (`IngestorClickHouseTest`, `IngestLoopTest`):**
- Crash after insert, before commit: 8 events, the first 5 already written. The next owner counts exactly 8, in both the fact table and the rollups.
- A ClickHouse outage, simulated with `docker pause`, loses nothing and duplicates nothing.

**Trade-offs:**
- Inserts per table scale with active partitions: about 24/s for `payment_events` at peak (48 partitions, 2 s blocks). That is fine for SharedMergeTree. If part counts climb, raise `max-block-wait`; the freshness budget N9 = 10 s allows up to about 8 s.
- Two commits per block instead of one.

### 2. Plain `KafkaConsumer` loops, not Spring Kafka listeners
The protocol needs:
- per-partition pause and resume (back-pressure while ClickHouse is down);
- commit metadata;
- reading the committed metadata on assignment.

A hand-written poll loop expresses this directly, and the loop is unit-testable with `MockConsumer`.

Other ingestion behaviour:
- Records that can't be decoded or mapped go, unchanged and with headers, to `<topic>.dlt`. The ingestor waits for the dead-letter topic's acknowledgement before committing.
- A replay after a rebalance can re-send a record to the dead-letter topic. That is acceptable: dead-letter consumers deduplicate on the original topic, partition and offset headers.

### 3. Events are read generically by field name
The analytics services decode Avro into `GenericRecord` (`libs/analytics-core`), not generated classes.

- **Gain:** a new payment event type with the usual envelope and payment shape is ingested without a deploy.
- **Cost:** field names are checked by tests (`IngestTopicTest` builds the real contract classes), not by the compiler.

### 4. Tenant isolation in ClickHouse: predicate plus row policy (the mechanism ADR-0011 left open)
- Every merchant-scoped statement includes `merchant_id = {merchant:UUID}`.
- A merchant's own requests run as `payguard_merchant_reader` with the per-query setting `SQL_payguard_merchant_id`. The row policies then return only that tenant's rows even if a predicate were missing.
- A query without the setting fails, so isolation fails closed.
- Ops requests run as `payguard_ops_reader`. Every cross-tenant and platform read is audit-logged.

SQL safety:
- All values are bound as query parameters.
- Identifiers (tables, dimensions, statuses) come only from allow-listed enums.
- ArchUnit restricts ClickHouse access to the ClickHouse adapter.

### 5. Query protection and caching
- **Concurrency cap:** a fair semaphore allows 32 concurrent ClickHouse queries per pod, with a 2 s queue wait; beyond that the API returns `503 analytics_busy` (retryable).
- **Per-query limit:** `max_execution_time=10`.
- **Result cache:** Caffeine, per pod, keyed by scope. Entries live 10 s for ranges touching the last 5 minutes, and 5 minutes for older ranges.
  - Not Redis: the results are small and cheap to recompute, and 4 pods at a 5-minute TTL is at most 4 extra queries per key.
- **Rollup choice:**
  - Totals read the minute rollup for ranges up to 31 days, and the hour rollup beyond.
  - Charts use the finest bucket that keeps points within `max_points`.
  - Breakdowns use the hour rollup (counted from the start of each hour).

### 6. Default currency is the dominant one in the range
analytics-api has no merchant-config projection. Without a `currency` filter, it uses the currency with the most activity in the range, falling back to `INR`. The dashboard contract text was updated to say so.

Revisit when merchant-service ships (Phase 5) if merchants want their configured default currency instead.

### 7. Live feed: per-connection mailbox; stream limit as a sorted set
- **Mailbox:** each SSE connection holds a mailbox. Alerts are queued (at most 100); only the newest frame is kept. A single drain task per connection writes on a virtual thread.
  - A slow browser drops frames, never alerts under normal load, and never blocks the hub or other viewers.
- **Stream limit (max 3 per user, across pods):**
  - Stored as a sorted set of stream id → last heartbeat, maintained by `sse_stream_acquire.lua`.
  - Streams that stop heart-beating (dead pod) stop counting after 45 s. A plain set with one TTL could lock a user out for 30 minutes.
  - If Redis is down, the limit falls back to 3 per user per pod.
- **Counters:** exact per 500 ms window, from each pod's broadcast consumer.
  - There is a tiny race at window swap: an event added during the swap can be lost from the frame.
  - Accepted because the feed is at-most-once by design (ADR-0012); REST refetch fills gaps.

## Known gaps
| Gap | Phase |
| --- | --- |
| Payout and audit topics are not ingested (no ClickHouse tables yet) | 6 / 7 |
| Audit records go to the `payguard.audit` log, not yet to `audit.event.events.v1` | 7 |
| Reviews queue endpoints (`/dashboard/v1/reviews`) | 6 (with the dashboard) |
| The freshness gauge also grows when there is simply no traffic; alerting should combine it with consumer lag | 7 |
| Performance at 1B rows (N5) to be proven by load tests on ClickHouse Cloud | 7 |
