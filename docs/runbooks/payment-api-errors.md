# Payment API errors (error-budget burn)

**What it means:** more than 0.05% of `POST /v1/payments*` at the gateway return 5xx. A 14.4× or 6× burn pages; 1× opens a ticket. Merchants see failed checkouts. Most retry with the same `Idempotency-Key`, which is safe.

## Confirm
1. Grafana "Payments": 5xx by route and by problem `code`:
   - `upstream_unavailable` / `upstream_timeout`: gateway → payment-service;
   - `internal_error`;
   - `overloaded`: load shedding;
   - `auth_unavailable`: merchant-service.
2. `kubectl -n payguard get pods -l app.kubernetes.io/name=payment-service`: crash loops? OOMKilled?
3. Was there a recent deploy? Run `helm -n payguard history payguard`. The CD SLO guard (`tools/release/slo-guard.sh`) rolls back fast burns automatically; check whether it already did.

## Mitigate
- **Bad deploy:** `helm -n payguard rollback payguard <revision>`.
- **`overloaded`** (503 from the gateway): scale the upstream with `kubectl -n payguard scale deploy/payment-service --replicas=<n>`. The HPA follows CPU only; I/O saturation needs a manual bump.
- **`auth_unavailable`:** merchant-service or its database is down. Cached credentials keep working for up to 5 minutes, so restore merchant-service first.
- **Database saturation:** see [database.md](database.md).

## Afterwards
- Find the first failing dependency in the traces (one trace per payment).
- Payments stuck in `AUTHORIZING` are resolved by the recovery job within about 30 s of the dependency returning. Verify that `SELECT count(*) FROM payments WHERE status = 'AUTHORIZING'` returns 0.
