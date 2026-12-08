# ADR-0006: Kafka topic design, keys, partitions and delivery semantics

- **Status:** Accepted
- **Date:** 2026-12-04

## Context
Kafka carries every state change between services: ~25k events/s at peak (capacity §3). The requirements are zero lost payments, per-payment ordering, consumers that scale to peak, and failures that stay contained (a poison message must not stall a partition for hours).

## Decision

### Cluster settings
Apache Kafka 4.x in KRaft mode (no ZooKeeper). 6 brokers across 3 AZs with rack awareness.

| Setting | Value | Why |
| --- | --- | --- |
| `default.replication.factor` | 3 | Survive one AZ loss |
| `min.insync.replicas` | 2 | With `acks=all`, an acknowledged write exists on ≥ 2 AZs |
| `unclean.leader.election.enable` | false | Never elect a replica that may be missing acknowledged data |
| Producers | `enable.idempotence=true`, `acks=all`, `compression.type=zstd`, `linger.ms=5` | No duplicates from producer retries; ~3× compression |
| Consumers | manual commit after processing, `isolation.level=read_committed`, `client.rack` set | At-least-once; follower fetching avoids cross-AZ traffic charges |

### Naming
`<domain>.<entity>.<kind>.v<major>`, where kind ∈ `events` (facts), `state` (compacted latest state) or `commands`. Error-handling topics append `.retry.<n>` and `.dlt`.

### Topics (v1)

| Topic | Key | Partitions | Retention / cleanup | Producer → consumers |
| --- | --- | --- | --- | --- |
| `payments.payment.events.v1` | `payment_id` | 48 | 7 d, delete | payment-service (outbox) → ledger, notification, analytics-ingestor, analytics-api (live feed) |
| `payments.payout.events.v1` | `merchant_id` | 12 | 7 d, delete | payment-service → ledger, notification, analytics |
| `ledger.posting.events.v1` | source id (`payment_id`/`payout_id`) | 48 | 30 d, delete | ledger (outbox) → payment-service (rejections only), analytics |
| `fraud.decision.events.v1` | `payment_id` | 48 | 7 d, delete | fraud-service (direct) → analytics, model-training export |
| `merchants.merchant.state.v1` | `merchant_id` | 12 | **compacted** | merchant-service → gateway, payment, fraud, notification (local config projections). **No secrets** in this topic |
| `merchants.webhook-endpoint.state.v1` | `endpoint_id` | 12 | **compacted** | merchant-service → notification (URLs, subscribed events, status; the signing secret is fetched over the internal API, never published) |
| `notifications.webhook-delivery.events.v1` | `merchant_id` | 24 | 7 d, delete | notification → analytics |

Refunds and captures are published on `payments.payment.events.v1` with the payment's key, so a consumer always sees `Authorized → Captured → Refunded` in order.

### Partition keys
- **`payment_id` for payment-scoped topics**, not `merchant_id`: the largest merchant is 20% of traffic (A3), so merchant keys would make one partition 10× hotter than the rest. Per-merchant ordering isn't needed; per-payment ordering is.
- **`merchant_id` for payouts and config**: low volume, and per-merchant ordering matters there (payout sequence, latest config wins).

### Partition count math
Main topics: 15k msg/s at peak × 3 growth = 45k msg/s, ÷ ~1k msg/s per partition-consumer (ledger, the slowest group) → **48**. Low-volume topics: 6–12 (enough parallelism; more partitions only add rebalance and recovery cost).

### Delivery semantics, per topic

| Path | Semantics | How |
| --- | --- | --- |
| Outbox → Kafka (Debezium) | Effectively once into Kafka | Kafka Connect **exactly-once source support** (`exactly.once.source.support=enabled`), so a connector restart doesn't republish committed offsets |
| Kafka → ledger | At-least-once + **idempotent consumer** | Unique `(source_id, posting_type)` + inbox table in the same DB transaction as the posting |
| Kafka → notification | At-least-once delivery to merchants (documented) | Every webhook carries the `event_id`; merchants deduplicate (contract) |
| Kafka → ClickHouse | At-least-once + deduplicated inserts | `insert_deduplication_token` derived from topic-partition-offset range (ADR-0011) |
| fraud-service → Kafka | At-most-once acceptable | Analytics copy only; the payment event carries the authoritative decision |
| Kafka → Kafka transactions (EOS v2) | **Not used in v1** | No service does read-process-write purely within Kafka. Adding transactions where every sink is already idempotent would cost latency and complexity for no guarantee we lack |

### Retries, dead letters and poison messages
- **Deserialisation or schema errors** (true poison): straight to `<topic>.dlt` with the original bytes and error headers, with **no retries**, because retrying can't fix them.
- *Corrected by [ADR-0029 §3](0029-final-review-corrections.md): all consumers use bounded blocking retries, then the DLT; retry topics are not used, and the re-drive tool is a documented procedure.*
- **Transient processing errors** (DB timeout, ClickHouse unavailable): non-blocking retry topics `.retry.0` (1 s), `.retry.1` (10 s), `.retry.2` (60 s), then `.dlt`. The main partition keeps flowing. Cost: ordering is relaxed only for the failed message, which consumers tolerate because they're idempotent and version-check aggregates.
- **Business rejections** (e.g. ledger: merchant frozen) are **not** errors: they become domain events (`LedgerPostingRejected`).
- **Webhook back-off up to 72 h is not done with retry topics.** It is a business schedule stored in notification-service's database (`next_attempt_at`), because it needs per-endpoint pause and disable, manual resend, and "next attempt" visibility for merchants. Seven long-delay topics would give us none of those.
- Every DLT has an alert (> 0 messages in 5 min) and a re-drive tool (Phase 5 runbook).

### Back-pressure and lag
- Kafka consumers *pull*, which is natural back-pressure. Consumers process in bounded batches and call `pause()` on partitions when a downstream store slows (e.g. ClickHouse insert latency > 2 s), then `resume()`.
- Lag is monitored as **time lag** (seconds behind the newest message), not offset count. Alert at > 30 s for ledger/notification and > 60 s for analytics.
- Consumers autoscale on lag (KEDA), capped at the partition count.

## Consequences
- Positive: no acknowledged event loss across an AZ failure; per-payment ordering; poison messages isolated; clear semantics per path.
- Negative: idempotency is every consumer's responsibility (enforced by shared library + contract tests); retry topics triple the topic count.
- **Gave up:** end-to-end exactly-once (impossible across Kafka + Postgres + HTTP anyway); we get *effectively-once* through idempotency.

## Revisit when
- A Kafka-to-Kafka stream processor appears (e.g. real-time aggregates in Kafka Streams): enable EOS v2 for that processor.
- Sustained growth reaches 2/3 of the 45k msg/s planning figure: plan a topic `.v2` with more partitions (partitions can't be added without re-mapping keys).
