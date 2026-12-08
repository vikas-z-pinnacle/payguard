# Fraud scoring unavailable (fallback policy in use)

**What it means:** fraud-service returns errors or misses its 150 ms budget, so payment-service decides with each merchant's fallback policy (ADR-0003):
- `THRESHOLD` approves up to the merchant's limit;
- `ALLOW_ALL` approves everything;
- `DECLINE_ALL` declines everything.

These payments carry `risk.unscored = true`. Fraud exposure rises, so this alert pages.

The alert fires when more than 1% of payment-service's fraud calls ended unscored for 5 minutes (`payguard_payment_fraud_calls_total{outcome="unavailable"}`). It is measured by the caller on purpose: a stopped or overloaded fraud-service can't report the calls it never answered.

## Confirm
- Are the fraud-service pods healthy? What is the p99 latency of `/internal/v1/scores`?
- Is redis-fraud reachable? If Redis is down, fraud-service still scores in **degraded** mode (rules without velocity features); that raises `FraudScoringDegraded` (ticket), not this page, but failing Redis connections add latency and can push scores over budget.
  - `fraud_velocity_degraded_total` counts degraded scores. If it rises with every request, Redis is unreachable or misconfigured (check `REDIS_FRAUD_HOST` / `REDIS_FRAUD_PORT`).
- Did a rollout just happen? New pods warm up before they report ready (log line `Warm-up done`). A short burst of fallbacks after a deploy, with `Warm-up: Redis not reachable` in the logs, points at Redis, not at the deploy.
- Check the dashboard's "Decided by fallback" figure per merchant.

## Mitigate
- **Load:** scoring is CPU-bound. Scale with `kubectl -n payguard scale deploy/fraud-service --replicas=<n>`.
- **Bad model or rules deploy:** roll back.
- **Long outage, high-risk merchants:** ops can switch the merchant's fallback to `DECLINE_ALL` (dashboard → Settings → Fraud policy).

## Afterwards
Unscored payments can still be reviewed. Query ClickHouse `payment_events` for `fraud_unscored = 1` in the incident window and send high-value payments to manual review.

Verified behaviour (`tools/chaos/chaos.sh fraud`): small payments are approved by the fallback and flagged unscored; payments above the threshold are declined.
