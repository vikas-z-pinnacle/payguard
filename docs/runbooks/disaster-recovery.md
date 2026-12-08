# Disaster recovery (region failover)

Targets and topology are in [ADR-0018](../adr/0018-multi-region-dr.md): RPO ≤ 1 min for payments and the ledger, RTO ≤ 30 min, warm standby region.

## Decide
The incident commander declares a regional disaster when the primary region can't meet the payment SLO and the cloud provider confirms a regional issue. Partial outages (one AZ, one dependency) are handled in-region.

## Fail over
1. **Freeze deploys:** disable the `production` environment in the CD workflow.
2. **Promote the standby databases** (Aurora global database `failover-global-cluster`). Record the promotion time as RPO evidence.
3. **Kafka:** point consumers at the standby cluster (MSK Replicator). The replicator translates consumer offsets, and consumers are idempotent, so replaying a few seconds of events is safe.
4. **Redis:** the standby region's clusters start empty. Idempotency falls back to Postgres; sessions are lost, so users sign in again.
5. **Scale the standby EKS deployments** to production size:
   ```bash
   helm upgrade payguard deploy/helm/payguard -n payguard --set global.environment=dr
   ```
6. **Switch DNS:** Route 53 failover records for the `api.` and `dashboard.` hosts.
7. **Verify:**
   - a signed probe payment: `node tools/loadgen/payguard.mjs payments --count 1`;
   - the ledger balance;
   - dashboard data freshness.

## After
- Reconcile the ledger against the acquirer's settlement files for the failover window.
- Payments that were `AUTHORIZING` at the moment of failure are resolved by the recovery job, using the acquirer status query.
- Fail back only in a planned window, following the same steps in the same order.
