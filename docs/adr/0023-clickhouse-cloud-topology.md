# ADR-0023: ClickHouse topology on ClickHouse Cloud; ingestor shard routing only for self-managed

- **Status:** Accepted. Supersedes the *shard routing* part of ADR-0011's ingestion decision and the "3 shards × 2 replicas" sizing in capacity planning §5.
- **Date:** 2026-12-05

## Context
- ADR-0011 has the ingestor hash `payment_id` to a shard and insert into each shard's local `Replicated*` table.
- ADR-0015 later chose **ClickHouse Cloud** for production. There, tables use SharedMergeTree: storage is in object storage, every replica can read all data, and a service has **no user-visible shards**. Queries scale with parallel replicas.
- The two decisions contradict each other.

## Options considered

| Option | Pros | Cons |
| --- | --- | --- |
| A. Self-managed sharded cluster (keep ADR-0011 routing) | Full control; data residency anywhere | We operate Keeper, replication, resharding, backups |
| B. **ClickHouse Cloud** (single logical table, parallel replicas) | No shard routing or resharding; storage/compute separation; managed backups | Vendor dependency; per-query cost model to watch |

## Decision
**Option B in production.**
- The ingestor inserts into one table per fact. Deduplication tokens become `topic-partition-firstOffset-lastOffset` (no shard component).
- Query capacity scales by adding replicas.
- Sizing is in vCPU/RAM per replica, not node counts: start with 3 replicas of 32 vCPU and adjust from load tests (Phase 7).

**Self-managed fallback** (if cost or data residency requires it):
- The migration runner rewrites engines to `Replicated*` with `ON CLUSTER`;
- the ingestor enables shard routing by `cityHash64(payment_id)` (ADR-0011's design, kept dormant behind configuration).

The DDL in `analytics/clickhouse/migrations` uses plain MergeTree engines, which run unchanged locally and on Cloud.

## Consequences
- Positive: one ingestion path, no resharding problem, simpler local/dev parity.
- Negative: the 1B-rows-in-2 s target (N5) now depends on parallel-replica performance on Cloud; it must be proven in Phase 7 load tests rather than by the per-shard arithmetic in capacity §5.
