# ADR-0004: PostgreSQL per service for OLTP; partition by time, don't shard at launch

- **Status:** Accepted
- **Date:** 2026-12-04

## Context
Payments, ledger, merchants and webhook deliveries need ACID transactions, unique constraints (idempotency backstop), foreign keys within a service, and row-level security for tenant isolation. Capacity math ([02](../02-capacity-planning.md) §2): payment-service peaks at **~11k transactions/s, ~35k row writes/s**, ~12 TB hot data at 180-day retention. The ledger needs ~60 batched transactions/s, 3.9 TB hot.

The brief mandates database-per-service and allows PostgreSQL.

## Options considered

| Option | Pros | Cons |
| --- | --- | --- |
| A. PostgreSQL, single primary per service + synchronous standby, time partitioning | Mature, strong consistency, RLS, rich SQL, excellent tooling (Flyway, Testcontainers, Debezium) | One primary has a write ceiling; large tables need partitioning discipline |
| B. PostgreSQL sharded from day one (Citus or app-level by `merchant_id`) | Horizontal write scale | Cross-shard queries and resharding complexity now, for capacity we don't need yet (~3× headroom on one primary) |
| C. Distributed SQL (CockroachDB, YugabyteDB, Spanner) | Horizontal scale with SQL | Higher per-transaction latency (consensus writes ~5–15 ms more), different operational model, weaker Debezium/RLS story; licensing (CockroachDB) |
| D. NoSQL (Cassandra/DynamoDB) for payments | Massive write scale | No multi-row transactions; outbox and idempotency guarantees get much harder; wrong fit for a state machine with invariants |

## Decision
**Option A**, applied to all four OLTP services.

- **HA:** primary + **synchronous** standby in a second AZ (`synchronous_commit=on`, quorum of 1) → RPO 0 for an AZ loss. Plus an async read replica for ops reads and an async cross-region replica (ADR-0018).
- **Partitioning:** `payments`, `payment_attempts`, `outbox` and ledger `entries` are **range-partitioned by month** (`outbox` by day). Archiving = detach the partition, export to object storage, drop it.
- **Keys:** UUIDv7 primary keys (time-ordered, so B-tree inserts stay local); `merchant_id` on every tenant-owned row and leading every tenant-scoped index.
- **Data access:** Spring `JdbcClient` with hand-written SQL, not JPA (ADR-0014); optimistic locking via a `version` column on aggregates.
- **Connections:** HikariCP pools sized from Little's law (≈ 20 per pod); PgBouncer in transaction mode only if pod count × pool size exceeds ~400 connections per primary.

## Consequences
- Positive: strong consistency, simple transactions, proven tooling; the system can grow ~3× before the next step.
- Negative: a single write primary per service is a vertical-scaling ceiling, and 12 TB of hot payments is operationally heavy (backup verification, major-version upgrades).
- **Gave up:** effortless horizontal write scale. We keep the door open by putting `merchant_id` in every key so a later shard-by-merchant is a data migration, not a redesign.

## Revisit when
Sustained > 60% of measured write capacity on the payment primary, hot data > 15 TB, or p99 commit latency > 15 ms. Next step: shard payment-service by `merchant_id` (Citus or application-level routing), starting with the largest merchants isolated on their own shard.
