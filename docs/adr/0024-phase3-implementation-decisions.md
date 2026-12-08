# ADR-0024: Implementation decisions and refinements from Phase 3

- **Status:** Accepted. Refines ADR-0006 (error handling for batch consumers), ADR-0008 (job leadership) and ADR-0009 (follow-up operations).
- **Date:** 2026-12-05

## Context
Building and testing payment-, ledger- and fraud-service against real PostgreSQL, Redis and Kafka (Testcontainers) settled several details the earlier ADRs left open, and exposed two defects that would have reached production.

## Decisions

| # | Decision | Why | Gave up |
| --- | --- | --- | --- |
| 1 | **Batch consumers** (ledger postings) use blocking retries with exponential back-off (1 s → 30 s), then route the failing record to `<topic>.dlt`. Non-blocking retry topics remain the rule for record-at-a-time consumers (*superseded by [ADR-0029 §3](0029-final-review-corrections.md): blocking retries everywhere*) | A ledger batch is one DB transaction; Spring's non-blocking retry topics don't support batch listeners. Deserialisation failures skip retries and go straight to the DLT | During a retry, that partition pauses for up to 30 s (consumer lag alert covers it) |
| 2 | Poison messages are never skipped: a null value from `ErrorHandlingDeserializer` fails the batch record explicitly (`BatchListenerFailedException`) | Found in testing: batch listeners otherwise receive `null` and would silently drop the event | — |
| 3 | `avro.use.logical.type.converters=true` on every Avro serializer and deserializer (outbox, producers, consumers) | Generated classes use `UUID`/`Instant` for `uuid`/`timestamp-micros`; without the flag Confluent's (de)serializers ignore logical types | — |
| 4 | Internal HTTP clients pin **HTTP/1.1** (JDK `HttpClient` defaults to HTTP/2 with h2c upgrade) | Found in testing: the upgrade request lost its body at the receiving server, the fraud call failed, and the fallback policy approved a payment that fraud would have declined. ADR-0017 already specifies HTTP/1.1 keep-alive | — |
| 5 | Capture, cancel, refund and payout requests use **database-only idempotency** (`idempotency_keys`); only `POST /v1/payments` (5,000/s) uses the Redis fast path | Follow-up operations are a few hundred per second at most; one indexed insert is cheaper than a second store to keep consistent | A few milliseconds per follow-up request |
| 6 | **No leader election for the recovery and settlement jobs.** Recovery relies on optimistic locking (a concurrent resolver gets 0 rows); settlement ids are derived from (cutoff, account), so a duplicate run inserts nothing | Correctness by construction beats a lock that can expire mid-run; replaces ADR-0008's Redis job locks for these jobs | Some duplicated reads when several pods run the job |
| 7 | Payout creation order: **idempotency key (names the payout id) → ledger reservation (idempotent by payout id) → payout row + event** | A crash between steps is resumed by the merchant's retry with the same key; nothing is reserved twice or lost | A key can exist briefly without a payout row |
| 8 | Merchant state reaches ledger-service through a `merchant_status` projection (V2 migration) | A merchant can be frozen before it has ledger accounts | — |
| 9 | The reference risk model weights only **prior** activity (velocity counts include the current attempt) | Found in testing: every first payment scored ~20/100 | — |

## Known gaps carried forward (tracked for later phases)

| Gap | Phase |
| --- | --- |
| End-to-end CDC (Debezium reading the outbox) is verified only up to the outbox rows; Connect is wired in docker-compose | 5 / 7 |
| Bank-account lookup uses a configured adapter until merchant-service exists (`BankAccounts` port unchanged) | 5 |
| Customer PII is stored as keyed hashes only; envelope-encrypted columns (`*_enc`) need KMS integration | 7 |
| Refunds whose acquirer outcome is unknown stay `PENDING` until a reconciliation job (same pattern as payment recovery) | 5 |
| Review decisions (`approveReview`) exist in the domain; the ops endpoint ships with the dashboard | 6 |
| Partition-ahead and idempotency-purge jobs: SQL functions exist; scheduling ships with the platform jobs | 7 |
| Payout lifecycle after `PENDING` (bank rail batch, paid/failed) | 5 |
