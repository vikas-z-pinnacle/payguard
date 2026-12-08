# ADR-0019: OpenTelemetry-based observability; SLOs with error budgets and burn-rate alerts

- **Status:** Accepted
- **Date:** 2026-12-04

## Context
A payment crosses the gateway, 2–3 services, Kafka, Postgres, Redis and ClickHouse. Diagnosing a slow or failed payment requires following it everywhere. The brief requires structured logs with trace IDs, RED and USE metrics, distributed tracing, SLIs/SLOs with error budgets, and probes.

## Decision

### Telemetry pipeline (vendor-neutral)
- **OpenTelemetry Java agent** on every service: auto-instruments Spring MVC, RestClient, JDBC, Kafka (trace context in message headers, so a trace continues across the outbox and consumers), Lettuce and ClickHouse JDBC.
- **OTel Collector** (agent DaemonSet + gateway deployment) → **Tempo** (traces), **Prometheus** (metrics; Micrometer exposes them), **Loki** (logs), **Grafana** (dashboards and alerts). Each backend is swappable for a SaaS through the collector.
- **Tail sampling** at the collector: keep 100% of traces with errors or > 300 ms, 5% of the rest.
- **Logs:** JSON (Logback + logstash encoder) with `trace_id`, `span_id`, `merchant_id`, `payment_id`, `service`, `version`.
  - A PII/PAN masking filter is applied before output.
  - Successful-request access logs are sampled at 10%; errors are always kept.

### Metrics
- **RED per endpoint and consumer:** rate, errors, duration histograms with exemplars linking to traces.
- **USE per resource:** CPU, memory, GC; HikariCP pool usage and wait; Redis memory, ops and latency; Kafka **consumer time lag**; outbox replication-slot lag; ClickHouse insert latency, parts per partition, query duration.
- **Business signals** (often the first sign of an external failure):
  - approval rate, fraud decline rate and fallback-policy usage per merchant and acquirer;
  - webhook success rate;
  - payments stuck in `AUTHORIZING` for more than 30 s.
  - Anomaly alerts fire on sudden changes, for example an approval-rate drop of more than 10 points in 5 min.

### SLOs (30-day windows)

| SLO | SLI | Target | Error budget |
| --- | --- | --- | --- |
| Payment API availability | non-5xx / all `POST /v1/payments*` at the LB | 99.95% | 0.05% of requests (~750k of 1.5B/month) |
| Payment create latency | share of creates < 300 ms (excl. acquirer time) | 99% | 1% |
| Fraud scoring latency | share of scores < 100 ms | 99% | 1% |
| Webhook timeliness | first attempt < 10 s after event | 99% | 1% |
| Analytics freshness | events queryable < 10 s | 95% | 5% |
| Analytics query latency | dashboard queries < 2 s | 95% | 5% |
| Ledger correctness | balanced entries; reconciliation clean | 100% | **none**: any violation pages |

**Alerting: multi-window, multi-burn-rate** (as in the Google SRE workbook):
- page at 14.4× burn over 1 h (confirmed over 5 min);
- page at 6× over 6 h (confirmed over 30 min);
- ticket at 1× over 3 days.

Alerts are on symptoms (SLOs) and a short list of known causes (DLT not empty, replication-slot lag, Redis memory > 70%), never on every CPU spike.

**Error budget policy:** when a service exhausts its monthly budget, its next releases are reliability-only until the budget recovers, agreed with product up front.

### Health probes
Spring Boot Actuator health groups:
- `liveness`: process state only;
- `readiness`: DB, Redis and Kafka reachable, and consumers assigned where relevant.

Startup probes cover JVM warm-up. Probes never call other services, which prevents cascading restarts (ADR-0015).

## Consequences
- Positive: one trace per payment across sync and async hops; SLO-based paging keeps alerts meaningful.
- Negative: the telemetry stack is itself infrastructure to run and pay for; sampling means some successful requests have no trace.
- **Gave up:** 100% trace retention (cost), which we trade for keeping every error and slow trace.
