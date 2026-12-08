# Records on a dead-letter topic

**What it means:** a consumer could not process a record after its retries, or could not decode it. It moved the record to `<topic>.dlt` so the partition keeps flowing. That consumer has **not processed** the event and won't until it is replayed.

## Triage
1. Read the record headers:
   - analytics-ingestor: `x-dlt-reason`, `x-dlt-original-topic/partition/offset`, `x-dlt-consumer`;
   - ledger-service and notification-service: Spring's `kafka_dlt-exception-*` headers.
2. Classify the failure:
   - undecodable: a schema or registry problem;
   - invalid data: a producer bug;
   - transient: a failure that outlasted the retries, e.g. the database was down for more than 30 s.

## Replay
- Fix the cause first: deploy the consumer fix, or restore the dependency.
- Re-publish the records from `<topic>.dlt` to `<topic>` with the same key. Consumers are idempotent:
  - ledger: deterministic entry ids;
  - notification: derived delivery ids.
- **Analytics is the exception:** a replay becomes a new block, so the rollups would count those rows twice. Replay analytics DLT records only once, and only after confirming they never landed.
- **Ledger DLT records are money.** Replay them the same day, then run the reconciliation query in [ledger-mismatch.md](ledger-mismatch.md) for the affected window.

## Never
Delete a DLT record without recording why in the incident ticket.
