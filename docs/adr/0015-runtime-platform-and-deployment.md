# ADR-0015: Kubernetes with managed data stores; Docker Compose locally; zero-downtime deploys

- **Status:** Accepted
- **Date:** 2026-12-04

## Context
We need 99.95% availability across 3 AZs, autoscaling for 8.6× peaks, zero-downtime releases several times a day, and a one-command local environment (brief §6). The team should spend its operations effort on PayGuard, not on running databases.

## Options considered

| Concern | Options | Decision |
| --- | --- | --- |
| Compute | VMs + systemd; ECS; **Kubernetes (EKS)** | **EKS**: portable, rich autoscaling (HPA, KEDA on Kafka lag), PodDisruptionBudgets, Helm. ECS would be simpler but ties tooling to AWS and lacks KEDA-style lag scaling |
| PostgreSQL | Self-managed (CloudNativePG); **RDS PostgreSQL** | **RDS Multi-AZ** (synchronous standby), PITR, encrypted snapshots. Self-managing a 12 TB money database isn't where we add value |
| Kafka | Strimzi on K8s; Confluent Cloud; **Amazon MSK** | **MSK** (KRaft). Strimzi is a valid fallback for other clouds |
| Redis | Self-managed; **ElastiCache (cluster mode)** | **ElastiCache**. The engine may be Valkey (protocol-compatible Redis fork, lower cost); our code uses only the Redis protocol |
| ClickHouse | Self-managed (Altinity operator); **ClickHouse Cloud** | **ClickHouse Cloud** (AWS, same region) for production; self-managed via the operator is the documented fallback if cost or data-residency requires it |
| Kafka Connect + Debezium, Schema Registry, Keycloak, Linkerd | Run on EKS | Run on EKS (small, stateless or Kafka-backed) |

### Local development
`docker compose up` starts everything with seed data:
- Postgres (one instance, one database per service), Kafka (KRaft, single broker), Schema Registry, Kafka Connect + Debezium (connectors auto-registered), two Redis instances, ClickHouse (single node), Keycloak (realm imported with demo users), all 8 services, and the dashboard.
- An optional `observability` profile adds Prometheus, Grafana, Tempo and Loki.
- Local Redis runs single-node; hash-tag discipline is still verified by tests that run against a Redis Cluster container in CI.

### Zero-downtime deployment
- **Rolling updates:** `maxUnavailable: 0`, `maxSurge: 25%`; PodDisruptionBudgets (`minAvailable: 75%`); pods spread across AZs.
- **Probes:**
  - startup probe for JVM warm-up;
  - readiness = can serve: dependencies reachable, Kafka consumers assigned;
  - liveness = process healthy only, **never** dependent on downstream services, so an outage doesn't cascade into restart loops.
- **Graceful shutdown:**
  - a `preStop` sleep (10 s) lets the load balancer stop routing;
  - Spring `server.shutdown=graceful` (30 s) drains in-flight requests;
  - Kafka consumers stop polling, finish their batch, commit and close (cooperative-sticky rebalancing).
- **Database migrations: expand → migrate → contract.**
  - Migrations run as a Helm pre-upgrade job and are backward compatible with the running version.
  - Destructive changes ship one release later.
- **Progressive delivery:** canary 5% → 25% → 100% (Argo Rollouts), with automatic rollback when error rate or p99 latency breaches the SLO burn threshold.

## Consequences
- Positive: operational effort focused on our services; managed HA and backups for every stateful component; repeatable local environment.
- Negative: AWS coupling for data stores (mitigated: all are open-source engines with portable alternatives listed); Kubernetes expertise required.
- **Gave up:** full control of database tuning and versions in production, and the lower unit cost of self-managing at very large scale.
