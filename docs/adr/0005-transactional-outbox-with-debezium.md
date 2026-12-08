# ADR-0005: Transactional outbox published by Debezium CDC

- **Status:** Accepted
- **Date:** 2026-12-04

## Context
A service that changes state and then publishes to Kafka makes a **dual write**: if the process crashes between the commit and the publish, the event is lost (or, with publish-first, an event describes a change that never committed). For payments that means a captured payment with no ledger entry or webhook. The brief forbids dual writes.

Volume: ~2.5 outbox events per payment → **12,500 events/s at peak** from payment-service, and ordering must hold per payment.

## Options considered

| Option | Pros | Cons |
| --- | --- | --- |
| A. Polling publisher (`SELECT … FOR UPDATE SKIP LOCKED` every ~50 ms, publish, mark sent) | No extra infrastructure; easy to test | Every event is written twice (insert + mark-sent update): ~25k extra writes/s at peak on the busiest primary. Polling adds 50–100 ms latency and constant load. **Per-aggregate ordering breaks** when several publisher instances run, unless work is partitioned by key range |
| B. **Debezium CDC with the Outbox Event Router** (reads the WAL; routes rows to topics by `aggregate_type`; key = `aggregate_id`) | No extra writes; commit-order preserved; ~10–50 ms latency; no polling load | Needs Kafka Connect; a replication slot that **retains WAL if the connector stops** (disk-fill risk); one more component to operate |
| C. Listen/notify or application-level "publish after commit" hooks | Simple | Not crash-safe: it is still a dual write |

## Decision
**Option B** for payment-service, ledger-service and merchant-service.

- Outbox table per service: `id (UUIDv7), aggregate_type, aggregate_id, event_type, payload (Avro bytes), headers (trace context, tenant), created_at`. Partitioned **by day** and dropped after 3 days. Debezium only needs the WAL, so outbox rows are never updated or deleted individually.
- Events are serialised to Avro **in the service** (schema-checked at write time) and the connector passes the bytes through.
- Kafka message key = `aggregate_id` (payment id), so per-payment ordering is preserved end to end.
- **Guardrails for the replication slot** (the main risk): alert when slot lag exceeds 1 GB or 5 minutes; cap retained WAL with `max_slot_wal_keep_size` (100 GB) so a dead connector can't fill the primary's disk (exceeding it invalidates the slot and triggers a re-snapshot runbook); Connect runs with 3 workers.

fraud-service publishes decision events **directly** (no outbox): it has no database, and the payment's copy of the decision (in payment-service's own outbox event) is the system of record. A lost fraud event loses only analytics data.

## Consequences
- Positive: no dual writes, no write amplification on the hottest database, per-payment ordering, low latency.
- Negative: Kafka Connect + Debezium to operate and upgrade; local development needs a Connect container; replication-slot monitoring is mandatory.
- **Gave up:** the operational simplicity of a library-only polling publisher.

## Revisit when
If Kafka Connect becomes the most frequent incident source, fall back to option A with key-range-partitioned publishers for low-volume services first.
