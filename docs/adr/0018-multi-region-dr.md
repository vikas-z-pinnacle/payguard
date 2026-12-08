# ADR-0018: Multi-region disaster recovery: active-passive warm standby

- **Status:** Accepted (designed now; built after launch)
- **Date:** 2026-12-04

## Context
99.95% availability (21.9 min/month) is achievable within one region across 3 AZs. A full region outage is rare but possible, and a payments platform must survive it with a bounded data loss and recovery time. "Zero lost payments" (N6) must be reconciled with physics: synchronous cross-region commits add 30–100 ms per write.

## Options considered

| Strategy | RPO | RTO | Cost | Verdict |
| --- | --- | --- | --- | --- |
| Backup and restore in another region | Hours | Hours to a day | Lowest | Too slow for payments |
| Pilot light (data replicated, compute off) | Seconds–minutes | 1–2 h | Low | RTO too long |
| **Warm standby** (data replicated, reduced compute running) | **≤ 60 s** | **≤ 30 min** | Medium | **Chosen** |
| Active-active (both regions take writes) | ~0 | ~0 | Highest | The ledger's strong consistency and global idempotency would need cross-region consensus on every payment (+30–100 ms, which breaks the 300 ms p99) or complex per-merchant region pinning plus conflict handling. Not justified by the requirements |

## Decision
**Warm standby** in a second region.

| Component | Replication to DR region | RPO |
| --- | --- | --- |
| PostgreSQL (all services) | RDS cross-region read replicas (async, typically sub-second lag; alert at 30 s) | ≤ 60 s |
| Kafka | MirrorMaker 2 / MSK Replicator for business topics, with consumer-offset translation | ≤ 60 s |
| Redis | **Not replicated.** Idempotency is backed by Postgres; rate limits restart; fraud features rebuild within their windows (scores run degraded at first) | n/a |
| ClickHouse | Daily backups to cross-region object storage + re-ingest from replicated Kafka | ≤ 24 h for analytics (acceptable: not a system of record) |
| Ledger archive, audit logs | Object storage cross-region replication with compliance lock | ≤ 15 min |
| Compute | EKS cluster running at ~30% of primary capacity, scales out on failover | — |

**Failover is a human decision** (incident commander), to avoid split-brain on a partial outage:
1. Freeze the primary: the gateway goes read-only if reachable.
2. Promote the RDS replicas.
3. Point consumers at the mirrored topics.
4. Switch Route 53 failover records (60 s TTL). Merchants keep the same hostnames.
5. Scale out compute.

**Recovering the ≤ 60 s window:** the acquirer is the second system of record for authorisations. A reconciliation job matches the acquirer's transaction reports against our database by payment id, then re-creates missing payments and posts their ledger entries. This is how "zero lost payments" holds even through a region loss: a payment may be *late*, never *lost*.

**Testing:** a DR game day twice a year (full failover to the standby and back), plus a quarterly restore test of each database from backups (restore + checksum + invariant checks).

### Backup and restore strategy (single region)
- **Postgres:** automated backups + PITR (35 days); monthly snapshots copied cross-region and kept 1 year; ledger partitions archived to WORM storage for 7 years.
- **Kafka:** not backed up. It is a transport; sources of truth are the databases and archives, and outbox events can be regenerated from Postgres history if ever needed.
- **ClickHouse:** daily native backups to object storage (incremental), 30-day retention; any table can also be rebuilt from Kafka (7–30 days) plus the archives.
- **Restore drills** verify RTO numbers; untested backups count as nonexistent.

## Consequences
- Positive: region loss is survivable within 30 min with at most 60 s of payments recovered by reconciliation.
- Negative: the standby region costs ~30–40% of production; replication lag must be monitored; failover needs practice.
- **Gave up:** zero-RPO, zero-RTO region failover (active-active).
