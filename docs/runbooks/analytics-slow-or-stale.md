# Analytics slow or stale

**What it means:**
- `AnalyticsDataStale`: dashboard figures are more than 10 s old.
- `AnalyticsQueryLatencyBudgetBurn`: dashboard queries are slow.
- `ClickHouseInsertFailures`: analytics-ingestor inserts into ClickHouse are failing. Ingestion pauses and nothing is lost; data goes stale until inserts succeed.

Payments are unaffected: analytics is the read side.

## Stale
- **`payguard_ingest_insert_failures_total` rising:** ClickHouse is unavailable or rejecting inserts. The ingestor pauses those partitions and retries the same blocks. When ClickHouse recovers, the data arrives exactly once (ADR-0025; verified by `tools/chaos/chaos.sh clickhouse`).
- **No failures, but freshness is high:** consumer lag (see [consumer-lag.md](consumer-lag.md)). Scale analytics-ingestor, up to the partition count.
- **"Too many parts" errors:** raise `payguard.ingest.max-block-wait` to get fewer, larger inserts. The freshness budget allows up to about 8 s.

## Slow
- Find the slow queries in `system.query_log`, filtered by `user` = `merchant_api` or `ops_api`. Platform-wide scans of the raw table are the usual suspects, for example a decline-code breakdown over a long range.
- analytics-api returns `503 analytics_busy` when a pod reaches its limit of 32 concurrent queries. Scale analytics-api only if ClickHouse has headroom; otherwise add ClickHouse replicas.
- Reference latencies come from `tools/bench/clickhouse-benchmark.sh`; see docs/09-operations.md.
