# Webhook storm

**Alerts:**
- `WebhookDispatchBehind` (page): more than 5,000 deliveries are due and not sent for 10 minutes. Dispatch can't keep up.
- `WebhookBacklogGrowing` (ticket): more than 100,000 deliveries are queued and the number keeps growing for 30 minutes. Failing endpoints aren't recovering.

**What it means:** merchants receive their webhooks late. Payments themselves are unaffected: webhooks are a reaction to committed events (ADR-0003), and the delivery queue lives in notification-service's database, so nothing is lost while it drains.

The usual causes:
- **A traffic spike** (a flash sale; a replay of events) multiplies deliveries by the number of subscribed endpoints.
- **One large merchant's endpoint is down.** Its retries pile up. The per-endpoint circuit breaker and concurrency cap (10) keep it from starving others, but the backlog still grows.
- **Slow merchant endpoints** hold dispatch slots for up to the 5 s delivery timeout.
- **Many endpoints recover at once** after a shared outage (their CDN, a cloud region) and receive the whole backlog.

## Built-in controls (what is already limiting the storm)

| Control | Setting | Where |
| --- | --- | --- |
| Retry schedule | 1 min, 5 min, 30 min, 2 h, 6 h, 12 h, 24 h, ±10% jitter; stop after 72 h | `DeliveryRules` |
| Per-endpoint circuit breaker | Opens after 5 consecutive failures, for 1, 2, 4 … 60 min | `endpoint_health.circuit_open_until` |
| Per-endpoint concurrency | 10 in flight | `payguard.notification.per-endpoint-concurrency` |
| Delivery timeout | 5 s | `payguard.notification.delivery-timeout` |
| Batch claim | 200 deliveries per poll per pod, `FOR UPDATE SKIP LOCKED` | `payguard.notification.batch-size` |
| Total outbound connections | 2,000 per pod | `payguard.notification.max-connections` |

## Confirm
- **Gauges:** `max(payguard_webhook_deliveries_due)`, `max(payguard_webhook_deliveries_queued)` and `max(payguard_webhook_endpoints_circuit_open)`.
- **Which endpoints?** In the notification DB, as the owner role:
  ```sql
  SELECT endpoint_id, merchant_id, count(*) AS queued, min(next_attempt_at) AS oldest_due
  FROM webhook_deliveries
  WHERE status IN ('PENDING', 'FAILED_RETRYING')
  GROUP BY endpoint_id, merchant_id ORDER BY queued DESC LIMIT 20;

  SELECT endpoint_id, consecutive_failures, circuit_open_until, last_success_at
  FROM endpoint_health WHERE circuit_open_until > now() ORDER BY consecutive_failures DESC LIMIT 20;
  ```
- **Is dispatch itself healthy?** notification-service pods up, DB pool not saturated (`DatabasePoolSaturated`), HTTP client latency (`http_client_requests_seconds`).

## Mitigate
- **Spike, endpoints healthy** (`due` high, few open circuits): scale out with `kubectl -n payguard scale deploy/notification-service --replicas=<n>`. Claims use `SKIP LOCKED`, so pods split the work without coordination. Watch the notification DB pool and CPU.
- **One or a few endpoints failing:** nothing to do for other merchants; the breaker already protects them. Contact the merchant; their dashboard (Developers → Webhooks) shows the failures and lets them resend after fixing it.
- **The backlog would breach 72 h** (deliveries will expire): tell the affected merchants. They can list missed events with the API and resend from the dashboard.
- **Recovery wave** (many circuits closing together): the jitter and per-endpoint cap spread it out. Don't raise the concurrency cap during a storm; it moves the overload to merchants' servers.

## Afterwards
- Check that expired deliveries (`EXHAUSTED`) were communicated to their merchants.
- Endpoints that failed for days should be disabled. Today they are only paused by the breaker; auto-disable is on the roadmap (ADR-0028 known limitations).
