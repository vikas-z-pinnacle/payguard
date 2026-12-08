# 05 — Event Catalog

Every Kafka topic, its schemas, producer, consumers, key and guarantees. Schemas live in [`libs/events/src/main/avro`](../libs/events/src/main/avro) and are compiled and tested by `./gradlew :libs:events:test` (evolution rules of ADR-0007 enforced by `SchemaConventionsTest`).

**Conventions (ADR-0006, ADR-0007)**
- Topic name: `<domain>.<entity>.<kind>.v<major>`.
- Serialisation: Avro, Confluent wire format; subject strategy `TopicRecordNameStrategy`; compatibility `FULL_TRANSITIVE`.
- Every event starts with `EventEnvelope`: `event_id`, `event_type`, `event_version`, `occurred_at`, `merchant_id`, `aggregate_id`, `aggregate_version`, `producer`.
- Kafka headers: `traceparent` (W3C), `tracestate`, `correlation_id`.
- Message key = `envelope.aggregate_id` unless stated otherwise.
- Producers: `acks=all`, idempotent, zstd. Consumers: manual commit after processing; idempotent by `event_id` or a natural key.

## Topics

| Topic | Key | Part. | Retention | Producer (mechanism) | Consumers |
| --- | --- | --- | --- | --- | --- |
| `payments.payment.events.v1` | payment_id | 48 | 7 d | payment-service (outbox + Debezium) | ledger, notification, analytics-ingestor, analytics-api (live feed) |
| `payments.payout.events.v1` | merchant_id | 12 | 7 d | payment-service (outbox) | ledger, notification, analytics-ingestor |
| `ledger.posting.events.v1` | source_id | 48 | 30 d | ledger-service (outbox) | payment-service (rejections only), analytics-ingestor |
| `fraud.decision.events.v1` | payment_id | 48 | 7 d | fraud-service (direct, best effort) | analytics-ingestor, analytics-api (alerts), model-training export |
| `merchants.merchant.state.v1` | merchant_id | 12 | compacted | merchant-service (outbox) | api-gateway, payment-service, fraud-service, notification-service |
| `merchants.webhook-endpoint.state.v1` | endpoint_id | 12 | compacted (tombstone = deleted) | merchant-service (outbox) | notification-service |
| `notifications.webhook-delivery.events.v1` | merchant_id | 24 | 7 d | notification-service (direct, best effort) | analytics-ingestor |
| `audit.event.events.v1` | actor_id | 12 | 30 d (+ WORM archive) | all services (outbox where the service has one) | audit archiver, analytics-ingestor |
| `cdc.heartbeat.v1` | fixed (all zeros) | 1-3 | compacted, tombstones only (stays near-empty) | each Debezium connector (`cdc_heartbeat()` outbox row, every 10 s) | none. It exists so replication slots advance on quiet databases (ADR-0028 §9) |

Every consumed topic also has retry topics `<topic>.retry.0|1|2` (1 s, 10 s, 60 s) and a dead-letter topic `<topic>.dlt` per consumer group (ADR-0006).

## Schemas per topic

### `payments.payment.events.v1`
Every payment emits **exactly one outcome event**, then zero or more follow-ups. Each carries the full `PaymentDetails` snapshot, so consumers never need a lookup.

| Event | When | Extra fields | Webhook type |
| --- | --- | --- | --- |
| `PaymentAuthorized` | outcome: acquirer approved | `acquirer_reference`, `authorized_at` | `payment.authorized` |
| `PaymentRequiresReview` | outcome: authorised, capture held for review | `acquirer_reference` | `payment.requires_review` |
| `PaymentDeclined` | outcome: fraud or acquirer decline | `decline_source` (FRAUD/ACQUIRER), `decline_code` | `payment.declined` |
| `PaymentFailed` | outcome: technical, definitive failure | `failure_code` | `payment.failed` |
| `PaymentCaptured` | funds captured | `captured_amount_minor`, `captured_at` | `payment.captured` |
| `PaymentCanceled` | authorisation voided | `reason` | `payment.canceled` |
| `PaymentReversed` | compensation after ledger rejection | `reason`, `reversed_amount_minor` | `payment.reversed` |
| `RefundSucceeded` | refund completed | `refund_id`, `refund_amount_minor`, `reason` | `refund.succeeded` |
| `RefundFailed` | refund rejected | `refund_id`, `refund_amount_minor`, `failure_code` | `refund.failed` |

**Ledger postings triggered:**
- `PaymentCaptured` → `capture`;
- `RefundSucceeded` → `refund`;
- `PaymentReversed` → `reversal`.

### `payments.payout.events.v1`
| Event | Webhook type | Ledger effect |
| --- | --- | --- |
| `PayoutRequested` | `payout.pending` | none (reservation was posted synchronously) |
| `PayoutPaid` | `payout.paid` | `payout_settle` (reserved → in transit) |
| `PayoutFailed` | `payout.failed` | `payout_release` |
| `PayoutCanceled` | `payout.canceled` | `payout_release` |

### `ledger.posting.events.v1`
| Event | Notes |
| --- | --- |
| `JournalEntryPosted` | `entry_id` is deterministic from `(source_id, posting_type)` (ADR-0022), so replays are recognisable. Lines carry account type and Money |
| `LedgerPostingRejected` | Business rejection (e.g. `merchant_frozen`); payment-service compensates. Never used for technical errors |

### `fraud.decision.events.v1`
`FraudDecisionMade`: decision, score, reasons (code + points), degraded flag, model version, latency, and the **feature vector** used, for offline training. Lost events lose analytics only; the authoritative decision is on the payment.

### `merchants.*.state.v1` (compacted)
- `MerchantState`: status, fraud policy (thresholds and fallback), payouts flag, rate limit, and recently revoked API key ids (gateways drop cached credentials).
- `WebhookEndpointState`: URL, subscribed events, status, `secret_version`.
- **No secrets are ever published.** Consumers keep local projections (e.g. `merchant_config`, `endpoint_projection`) and ignore events with an `aggregate_version` lower than they have.

### `notifications.webhook-delivery.events.v1`
`WebhookDeliveryAttempted`: one per attempt (outcome, HTTP status, latency, next attempt). The merchant-facing delivery log reads the notification-service database; this topic feeds analytics.

### `audit.event.events.v1`
`AuditEventRecorded`: actor (user / API key / service / system), action, resource, outcome, hashed source IP, details.

## Delivery semantics summary

| Producer → consumer | Guarantee | Duplicate protection |
| --- | --- | --- |
| Outbox → Kafka | effectively once (Connect exactly-once source) | — |
| → ledger | at-least-once | deterministic `entry_id` primary key |
| → notification | at-least-once | `webhook_events.event_id` and deterministic delivery id primary keys |
| → analytics-ingestor | at-least-once | ClickHouse `insert_deduplication_token` (+ MV dedup) |
| → payment-service | at-least-once | `processed_events (event_id, consumer)` |
| → merchants (webhooks) | at-least-once | merchants deduplicate on `evt_` id (documented contract) |
