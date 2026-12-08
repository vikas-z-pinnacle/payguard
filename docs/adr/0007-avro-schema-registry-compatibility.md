# ADR-0007: Avro with a schema registry; FULL_TRANSITIVE compatibility

- **Status:** Accepted
- **Date:** 2026-12-04

## Context
Events are consumed by up to five services deployed independently, and kept for 7–30 days (longer in archives). A producer change must never break a consumer, in either deploy order, and old events must stay readable during replays.

## Options considered

| Format | Pros | Cons |
| --- | --- | --- |
| JSON (no schema) | Human-readable, zero tooling | 2–3× larger; no enforced contract; breaking changes are found in production |
| JSON Schema + registry | Readable, enforceable | Larger payloads; JSON Schema compatibility checking is weaker and slower than Avro's |
| Protobuf + registry | Compact, great codegen, natural if we used gRPC | Evolution rules are field-number based (good) but defaults are implicit; we don't use gRPC (ADR-0017), so no shared IDL benefit |
| **Avro + registry** | Compact; explicit defaults make evolution rules precise; first-class in Kafka Connect/Debezium and ClickHouse (`AvroConfluent`); `SpecificRecord` codegen in Java | Not human-readable on the wire (tooling needed); union types are awkward |

Registry: **Confluent Schema Registry** (widely supported serialisers, Testcontainers module). Its Community License allows our use (we don't offer it as a service). Apicurio Registry (Apache 2.0, Confluent-compatible API) is a drop-in replacement if licensing becomes a concern.

## Decision
- **Avro** for all Kafka events, schemas in `libs/events/src/main/avro`, Java classes generated at build time.
- **Subject naming: `TopicRecordNameStrategy`**, so one topic can carry several event types (`PaymentAuthorized`, `PaymentCaptured`, `RefundSucceeded`…). That keeps per-payment ordering across types, and compatibility is checked per type.
- **Compatibility: `FULL_TRANSITIVE`** on every subject: any version can read data written by any other version, in both directions, so consumers and producers can deploy in any order and replay any retained data.
- **Envelope fields** on every event: `event_id` (UUID), `event_type`, `event_version`, `occurred_at` (timestamp-micros), `merchant_id`, `aggregate_id`, `aggregate_version`. Trace context and correlation id travel in Kafka **headers** (W3C `traceparent`).
- **Money** is always `{ amount_minor: long, currency: string (ISO 4217) }`. Never floating point.

Evolution rules (enforced in CI by a registry compatibility check before merge):

| Allowed | Not allowed (needs a new `.v2` topic) |
| --- | --- |
| Add a field **with a default** | Remove a field without a default; rename a field (use `aliases` only for code renames) |
| Remove a field that has a default | Change a field's type (except Avro-legal promotions such as int → long) |
| Add an enum symbol **if the enum declares a `default` symbol** | Change the meaning of an existing field |

A breaking change ships as a new major topic with a **dual-publish window** (old and new topic in parallel until every consumer has moved), tracked in the event catalog.

## Consequences
- Positive: contracts enforced before deploy; small messages; safe replays.
- Negative: FULL_TRANSITIVE is strict: every new field needs a default, and some "obvious" changes need a new topic. Debugging needs tooling to decode Avro.
- **Gave up:** the readability of plain JSON on the wire.
