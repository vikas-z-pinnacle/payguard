# PostgreSQL

## Pool saturated (`hikaricp_connections_pending > 5`)
- **Slow queries:** check `pg_stat_activity` and `pg_stat_statements` on the service's database. The app roles have a `statement_timeout` (2-5 s), so a runaway query fails instead of holding a connection.
- **Ledger lock contention:** payouts take a row lock per merchant account (ADR-0010). Many concurrent payouts for one merchant queue by design.
- **Don't raise pool sizes blindly:** total connections = pods × pool size (e.g. 8 × 20 = 160 for payments).

## Failover (RDS Multi-AZ / Aurora)
- Expect 30-60 s of errors. Services retry whole use cases; payment requests return 503/504 and merchants retry with the same `Idempotency-Key`.
- After the failover, check that the Debezium connectors resumed (see [outbox-cdc-stalled.md](outbox-cdc-stalled.md)).

## Maintenance jobs
- The `maintenance-<db>` CronJobs run daily: they create partitions 16 days ahead, drop expired partitions and purge idempotency keys.
- If a job fails for many days, inserts eventually fail with "no partition for row". Run it manually:
  ```bash
  kubectl -n payguard create job --from=cronjob/maintenance-payments maintenance-now
  ```
