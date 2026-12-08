# Kafka consumer lag growing

**What it means:** a consumer group is falling behind. The impact depends on the group:

| Group | Impact |
| --- | --- |
| `ledger-service` | Balances and payouts lag (no money is lost; postings are idempotent) |
| `notification-service` | Webhooks arrive late (SLO: first attempt < 10 s) |
| `analytics-ingestor` | Dashboard data is stale |
| `payment-service-*` | Merchant config or ledger rejections are applied late |

## Confirm
- Run `kafka-consumer-groups --describe --group <group>`. Lag on every partition means a throughput problem; lag on one partition means a slow or poison record.
- Check the consumer logs for repeated errors. A batch that keeps failing blocks its partition until it goes to the DLT, which can take up to 30 s (ADR-0024 §1).

## Mitigate
- **Throughput:** scale the consumer deployment, up to the partition count (48 for payment events).
- **One partition stuck:** find the offset in the logs. If the record is poison and never reaches the DLT, see [dead-letter-topics.md](dead-letter-topics.md).
- **analytics-ingestor paused by ClickHouse errors:** see [analytics-slow-or-stale.md](analytics-slow-or-stale.md).

## Afterwards
If a traffic spike caused the lag, revisit the HPA limits and partition counts (capacity planning §3).
