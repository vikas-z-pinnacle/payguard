# 09 — Operations: environments, delivery, testing pyramid, observability

## Environments
| Environment | How | Purpose |
| --- | --- | --- |
| Local / CI full stack | `deploy/compose` via `tools/stack.sh up` | Development, demos, the full-stack e2e and chaos suites |
| Staging | Helm chart + `values-staging.yaml` on EKS; managed Kafka, Redis, Postgres, ClickHouse Cloud | Pre-production; every main-branch build deploys here automatically |
| Production | Helm chart (defaults); manual approval in the `production` GitHub environment | Live traffic |
| Sandbox (test keys) | Same chart, `global.livemode=false` | The merchant-facing test environment (`api.sandbox.payguard.example`) |

### Local stack
```bash
tools/stack.sh up      # dev keys → jars → images → 19 containers → waits until the dashboard and the Debezium connectors are ready
tools/stack.sh seed    # demo data through the real flows (onboarding, API key, 500 signed payments)
open http://localhost:8088          # ops/ops (PLATFORM_ADMIN), merchant/merchant
tools/stack.sh status | logs <service> | down
```
What runs in the stack:
- **Postgres** (logical decoding) with **Debezium** outbox connectors for payments, ledger and merchants;
- **Kafka** (KRaft) with the **Confluent schema registry**;
- **Redis** core and fraud;
- **ClickHouse** with the production migrations and roles;
- **Keycloak**, with the realm imported from `deploy/compose/keycloak`;
- the 8 services;
- **nginx** serving the dashboard and proxying the BFF paths.

## Delivery pipeline (`.github/workflows`)
1. **ci.yml**, on every push and PR:
   - contract checks;
   - `./gradlew build` (unit, Testcontainers integration, contract and architecture tests);
   - dashboard checks: `npm run verify` and Playwright;
   - Helm lint plus kubeconform;
   - images with a Trivy gate (critical/high with an available fix) and a CycloneDX SBOM;
   - the full-stack e2e and chaos suites on pushes, or on PRs labelled `fullstack`.

   Images are pushed only from main, tagged with the git SHA.
2. **cd.yml**:
   1. registers Avro schemas (the registry refuses incompatible changes);
   2. runs `helm upgrade --atomic` to staging, then smoke-tests it;
   3. after manual approval, deploys to production;
   4. `tools/release/slo-guard.sh` watches the error budget for 10 minutes and rolls back on a fast burn.

   Rollback means redeploying a previous SHA.
3. **Dependabot** checks Gradle, npm, Docker base images and Actions weekly, grouped by ecosystem.

## Testing pyramid (what each layer proves)
| Layer | Where | Count | What it proves |
| --- | --- | --- | --- |
| Unit | `*Test` per module | ~110 | Domain rules (state machines, posting rules, fraud rules, retry schedules, SSRF policy, crypto) |
| Integration | Testcontainers (Postgres, Redis, Kafka, ClickHouse) | ~90 | SQL + RLS, outbox, idempotency under concurrency, Kafka consumers, ClickHouse dedup, OIDC login flow |
| Contract | `OpenApiContract` in provider and consumer tests | in the above | Responses and stubs match `contracts/openapi` |
| Architecture | ArchUnit | 2-3 per service | Hexagonal dependency rules; crypto, SQL and HTTP only in their adapters |
| Frontend | Vitest + MSW, axe | 25 | Client rules, rendering and accessibility |
| Browser e2e | Playwright on the production build | 4 | Real browser behaviour with stubbed API, including colour contrast |
| Full-stack e2e | `dashboard-web/e2e-fullstack` | 1 journey | Browser → nginx → gateway → Keycloak → services → Debezium → Kafka → ledger and ClickHouse |
| Chaos | `tools/chaos/chaos.sh` | 6 scenarios | Redis down, fraud down, CDC down, ClickHouse paused, payment-service killed, schema registry down during a restart |
| Static analysis | `./gradlew build`, CI | every artifact | SpotBugs (Java), `javac -Werror`, ESLint and strict TypeScript, actionlint (workflows), promtool (alert rules), Helm lint and kubeconform, Trivy and `npm audit` |
| Load | `tools/load/k6` | 2 scripts | Throughput and latency SLOs with an open arrival model |
| Benchmark | `tools/bench/clickhouse-benchmark.sh` | 6 queries | Dashboard query latency on generated data (N5) |

## Observability
- **Metrics:** Micrometer → Prometheus (ServiceMonitors in the chart). SLO histogram buckets are set at 100 ms, 300 ms and 2 s.
- **Business metrics:**
  - `payguard_ingest_freshness_seconds`;
  - `payguard_ingest_rows_total`;
  - dead-letter counters;
  - fallback decisions (`risk.unscored`) in the data.
- **Alerts:** `templates/prometheusrule.yaml`. Multi-window burn-rate alerts cover payment availability and analytics latency/freshness; cause alerts cover DLT growth, consumer lag, replication-slot lag, Redis memory, DB pool and fraud fallback. Each alert links a runbook in [runbooks/](runbooks/README.md). Alerts are measured where the failure is visible: fraud fallbacks by payment-service (the caller), webhook backlog by gauges over the delivery table (ADR-0029 §2). The failure-mode analysis behind them is [10-fmea.md](10-fmea.md).
- **Traces:** Micrometer Tracing with OpenTelemetry, exported over OTLP when `MANAGEMENT_OTLP_TRACING_ENDPOINT` is set (the chart points it at the collector, sampling 10% in production and 100% in staging).
- **Logs:** JSON to stdout. Request ids are propagated by the gateway; the `payguard.audit` logger holds security-relevant actions.

## Data maintenance
CronJobs, one per database, run daily (`templates/maintenance.yaml`):
- create UUIDv7 partitions ahead (daily tables 16 days, monthly tables 3 months);
- drop partitions past retention (outbox 7 days, webhook tables 30 days);
- purge idempotency keys older than 7 days.

Each job runs as the schema owner and is idempotent.
