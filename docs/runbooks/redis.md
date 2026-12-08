# Redis

There are two clusters (ADR-0008). What happens when each is unavailable (verified by `tools/chaos/chaos.sh redis`):

| Cluster | Used for | When it is down |
| --- | --- | --- |
| redis-core | Idempotency fast path, rate limits, nonces, sessions, SSE stream limits | Payments continue (Postgres idempotency). Rate limits apply per pod. The nonce check is skipped. **Dashboard sessions fail closed:** users sign in again when Redis returns |
| redis-fraud | Velocity features | fraud-service scores in degraded mode (rules without velocity) |

## redis-core above 70% memory (`noeviction`)
- Writes fail when memory is full.
- Find the largest key families with `redis-cli --bigkeys`. Normal growth comes from sessions and idempotency keys (24 h TTL).
- Scale the node type or add shards before 85%.

## Failover
- ElastiCache Multi-AZ fails over in seconds and clients reconnect.
- Idempotency keys written in the last second may be lost. This is harmless because Postgres is the guarantee.
