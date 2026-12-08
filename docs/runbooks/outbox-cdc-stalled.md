# Outbox CDC stalled (Debezium replication slot lag)

**What it means:** Debezium is not reading a service's outbox.
- Payments and merchant changes still **succeed**: the event is in the outbox, written in the same transaction (ADR-0005).
- Downstream reactions wait: ledger, webhooks, analytics, and merchant config in payment-service.
- Postgres keeps WAL for the slot, so disk usage grows.

## Confirm
- Run `curl connect:8083/connectors/<name>/status` for `payments-outbox`, `ledger-outbox` and `merchants-outbox`. Is a task FAILED?
- Check the slot lag:
  ```sql
  SELECT slot_name, active,
         pg_size_pretty(pg_wal_lsn_diff(pg_current_wal_lsn(), confirmed_flush_lsn)) AS lag
  FROM pg_replication_slots;
  ```

- **Is the heartbeat flowing?** Each connector calls `cdc_heartbeat()` every 10 s, and the record reaches `cdc.heartbeat.v1`. This keeps a quiet database's slot moving; without it, one idle database holds the whole server's WAL. If the topic's end offsets stop growing:
  - check that the `debezium` role can still execute `cdc_heartbeat()`;
  - check that the connector config still has `heartbeat.action.query`.

## Mitigate
- **Failed task:** restart it with `curl -X POST connect:8083/connectors/<name>/tasks/0/restart`.
- **Connect cluster down:** restore it. The slot keeps its position, so nothing is lost; `tools/chaos/chaos.sh connect` verifies this, with payments accepted during the outage and the ledger catching up afterwards.
- **WAL disk filling (> 70%) and Connect can't recover soon:** increase storage first. Dropping the slot loses events and requires a re-snapshot plan; do it only with the incident commander's approval.

## Afterwards
- Check that every consumer caught up (consumer lag back to about 0).
- Check that the maintenance job is dropping outbox partitions older than 7 days.
