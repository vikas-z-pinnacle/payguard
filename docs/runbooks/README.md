# Runbooks

One page per alert (the alert rules in `deploy/helm/payguard/templates/prometheusrule.yaml` link here), plus procedures. Each page says what the alert means for customers, how to confirm it, how to mitigate first and what to fix afterwards.

| Runbook | Alerts / use |
| --- | --- |
| [payment-api-errors.md](payment-api-errors.md) | PaymentApiErrorBudget* (fast burn, slow burn, ticket) |
| [fraud-degraded.md](fraud-degraded.md) | FraudFallbackInUse (share of payment-service's fraud calls that fell back), FraudScoringDegraded |
| [consumer-lag.md](consumer-lag.md) | ConsumerLagGrowing |
| [dead-letter-topics.md](dead-letter-topics.md) | DeadLetterTopicReceivingRecords |
| [outbox-cdc-stalled.md](outbox-cdc-stalled.md) | OutboxReplicationSlotLag |
| [analytics-slow-or-stale.md](analytics-slow-or-stale.md) | AnalyticsDataStale, AnalyticsQueryLatencyBudgetBurn, ClickHouseInsertFailures (the required "ClickHouse insert failures" runbook) |
| [redis.md](redis.md) | RedisCoreMemoryHigh, Redis outages |
| [ledger-mismatch.md](ledger-mismatch.md) | Reconciliation finds payments and ledger disagreeing (captures without postings, wrong amounts) |
| [webhook-storm.md](webhook-storm.md) | WebhookDispatchBehind, WebhookBacklogGrowing |
| [database.md](database.md) | DatabasePoolSaturated, failover, maintenance jobs |
| [secret-compromise.md](secret-compromise.md) | API key, webhook secret, gateway key, KMS |
| [disaster-recovery.md](disaster-recovery.md) | Region failover (ADR-0018) |

**General rules:**
- Mitigate before diagnosing.
- Never edit ledger rows; post a correcting entry instead.
- Record every manual action, with a timestamp, in the incident channel.
- Hold a post-incident review within 5 working days.

The behaviours these pages promise (Redis down, fraud down, CDC down, ClickHouse paused, a crash mid-payment, schema registry down during a restart) are exercised by `tools/chaos/chaos.sh`.

The five incidents the original brief required have pages: consumer lag, Redis down, ClickHouse insert failures (analytics-slow-or-stale), ledger mismatch, webhook storm.
