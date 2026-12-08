# Ledger mismatch (payments and ledger disagree)

**What it means:** a captured payment has no ledger posting, or one with a different amount. Merchant balances and payouts come from the ledger, so a missing posting means the merchant is underpaid; a wrong amount means a wrong payout. This is a money-correctness incident: treat it as severity 1 until the scope is known.

The ledger enforces its own invariants: every entry balances, and rows are append-only (database triggers). A mismatch therefore means a posting is **missing or late**, or the posting rules are wrong. It never means an unbalanced ledger.

## How it is found
- The reconciliation query below, run daily and during incidents. (An automated job with an alert is on the roadmap, see [final review](../11-final-review.md).)
- A merchant reports a balance that doesn't match their captured payments.
- Related alerts: `ConsumerLagGrowing` (group `ledger-service`), `DeadLetterTopicReceivingRecords` (`payments.payment.events.v1.dlt`), `OutboxReplicationSlotLag`.

## Confirm
1. **Reconcile captures against capture postings** in ClickHouse. Both sides arrive through Kafka, and the query skips the last 10 minutes to avoid in-flight events:
   ```sql
   WITH
     captured AS (
       SELECT payment_id, any(merchant_id) AS merchant_id, any(currency) AS currency, max(event_amount_minor) AS amount
       FROM payguard.payment_events
       WHERE event_type = 'PaymentCaptured' AND occurred_at >= now() - INTERVAL 2 DAY AND occurred_at < now() - INTERVAL 10 MINUTE
       GROUP BY payment_id),
     booked AS (
       SELECT source_id AS payment_id, sum(amount_minor) AS amount
       FROM payguard.ledger_lines FINAL
       WHERE posting_type = 'capture' AND account_type = 'platform_acquirer_receivable' AND direction = 'DEBIT'
         AND posted_at >= now() - INTERVAL 3 DAY
       GROUP BY source_id)
   SELECT c.merchant_id, c.payment_id, c.currency, c.amount AS captured_minor, b.amount AS booked_minor,
          multiIf(b.payment_id = toUUID('00000000-0000-0000-0000-000000000000'), 'missing_in_ledger', 'amount_differs') AS problem
   FROM captured AS c
   LEFT JOIN booked AS b ON b.payment_id = c.payment_id
   WHERE b.payment_id = toUUID('00000000-0000-0000-0000-000000000000') OR b.amount != c.amount
   ORDER BY c.merchant_id
   LIMIT 1000
   ```
   No rows means reconciled. (Verified against the local stack: 291 captures reconciled; hiding one booking reports it as `missing_in_ledger`.)
2. **If ClickHouse itself is behind** (`AnalyticsDataStale`), it can't arbitrate. Check the sources of truth directly:
   - payments DB: `SELECT id, status, amount_captured_minor FROM payments WHERE id = '<payment_id>'`;
   - ledger DB: `SELECT * FROM journal_entries WHERE source_id = '<payment_id>'`.
3. **Classify every row:**
   - **Missing, recent:** ledger-service is behind. Check consumer lag, the DLT and the outbox slot.
   - **Missing, old:** an event was lost or parked. Check `payments.payment.events.v1.dlt`; look for `LedgerPostingRejected` (frozen merchant → compensation, which is expected).
   - **Amount differs:** a posting-rule or event-content defect. Stop and escalate to the ledger owners.

## Mitigate
- **Behind:** follow [consumer-lag.md](consumer-lag.md) and [outbox-cdc-stalled.md](outbox-cdc-stalled.md). Postings catch up by themselves.
- **Parked in the DLT:** fix the cause, then replay the DLT records ([dead-letter-topics.md](dead-letter-topics.md)).
- **Lost (not in the DLT, outside lag):** re-consume `payments.payment.events.v1` for the affected window. Ledger postings are replay-safe (deterministic entry ids, ADR-0010), so replaying books only what is missing:
  ```bash
  kafka-consumer-groups --bootstrap-server $KAFKA --group ledger-service --topic payments.payment.events.v1 \
    --reset-offsets --to-datetime 2026-12-05T10:00:00.000 --execute     # stop ledger-service consumers first
  ```
  Kafka keeps 7 days. Older events must be re-published from the payments outbox history by the payment-service owners.
- **Wrong amounts:** never edit ledger rows (the triggers forbid it). Freeze the affected merchants with `POST /dashboard/v1/admin/merchants/{merchant_id}/status` and `{"status": "frozen"}` (platform admin). A frozen merchant can't be paid out, and new captures are rejected and compensated. Then fix the rule, then post correcting entries. Today that is a reviewed SQL script run by the ledger owners. A correcting-entry API is on the roadmap.

## Afterwards
- Re-run the reconciliation until it returns no rows for the whole incident window.
- Tell affected merchants, and recalculate any payout made from a wrong balance.
- Add the root cause to the FMEA ([10-fmea.md](../10-fmea.md)).
