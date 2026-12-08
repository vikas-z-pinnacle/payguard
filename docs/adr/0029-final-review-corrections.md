# ADR-0029: Final review: corrections and decisions

- **Status:** Accepted. Corrects ADR-0006 (retry topics), ADR-0008 (cache stampede protection) and ADR-0024 §1. Records what the brief asked for that was deliberately not built.
- **Date:** 2026-12-05
- **Context:** the Phase 8 review compared every requirement, ADR and runbook with the code and the running system ([11-final-review.md](../11-final-review.md), [10-fmea.md](../10-fmea.md)). This ADR records the changes that review made and the places where the ADRs promised more than the code does.

## 1. Services that write the outbox are ready only once their schema ids are cached
**Context:** outbox events are serialized inside the business transaction (ADR-0005). The serializer looks schema ids up in the registry on first use. Tested live: a payment-service pod started during a registry outage reported **ready**, then failed every payment (5/5 → 502). A rolling deploy or HPA scale-out during an outage would have swapped working pods for broken ones.

**Options:**
1. Serialize outside the transaction. That brings back a dual write (rejected by ADR-0005).
2. Make the registry highly available and accept the risk. It still fails on any network partition between pods and the registry.
3. **Preload and gate readiness.** At startup, serialize one generated sample of every event type the service writes, which fills exactly the caches a real write uses. A readiness indicator (`outboxSchemas`) stays DOWN until that succeeds, retrying every 5 s; after that it stays UP.

**Decision:** option 3, in `libs/common-kafka` (`AvroPayloads.preload`, `OutboxSchemaReadiness`), for payment, ledger and merchant services.

**Consequences:**
- A rollout during a registry outage stalls: `maxUnavailable: 0` keeps the old pods, and `helm --atomic` rolls back on timeout. Payments continue on the old pods.
- Liveness stays UP, so Kubernetes doesn't restart-loop the new pods. The registry is still needed at least once per pod start, which is acceptable.
- Verified by `SchemaPreloadTest` (writes succeed with the registry off after a preload; readiness DOWN, then UP) and chaos scenario `registry`.

## 2. Alerts are measured where the failure is visible
- **`FraudFallbackInUse` now uses payment-service's own counter** (`payguard_payment_fraud_calls_total{outcome}`). It used fraud-service's 5xx rate, which goes silent exactly when fraud-service is down or too slow to answer. Verified live: with fraud-service stopped, 4 of 4 calls were counted as `unavailable`.
- **`FraudScoringDegraded`** (new): more than 5% of scores without velocity features. Phase 7's Redis port bug ran undetected because nothing alerted on this.
- **`WebhookDispatchBehind` / `WebhookBacklogGrowing`** (new), backed by notification-service gauges. Before this, the required webhook-storm runbook had nothing to page on.
- **`WebhookIngestFailures` → `ClickHouseInsertFailures`.** It never concerned webhooks.
- CI now checks every rule with `promtool` (25 rules) and every workflow with `actionlint`. That check found the CI workflow itself was invalid YAML, so no CI would have run.

## 3. Correction to ADR-0006 and ADR-0024: blocking retries everywhere, no retry topics
ADR-0006 specifies non-blocking retry topics (`.retry.0/1/2`) for record-at-a-time consumers, and ADR-0024 says that "remains the rule". **No consumer implements them.** All of them use bounded blocking retries with exponential back-off (at most 30–60 s), then the DLT. Deserialization errors skip retries.

**Decision:** keep blocking retries and make that the documented rule.
- **Why it is the better choice here:** most consumers are projections of ordered state:
  - merchant state, endpoint state;
  - payment lifecycle events;
  - ledger postings.

  A retry topic re-orders the failed record behind newer ones. That's harmless only where every consumer version-checks every aggregate, and proving that everywhere costs more than the retry topics save.
- **Gave up:** a partition can pause for up to a minute while one record retries. `ConsumerLagGrowing` and `DeadLetterTopicReceivingRecords` cover it.
- **Revisit when:** a consumer shows sustained lag from transient errors (not dependency outages). Then add retry topics to that consumer only.
- **Also corrected:** ADR-0006 promises a DLT "re-drive tool". Today there is a documented procedure only (runbook dead-letter-topics); a tool is on the roadmap.

## 4. Correction to ADR-0008: cache stampede protection is narrower than promised
ADR-0008 lists:
- single-flight loading;
- jittered TTLs;
- probabilistic early refresh.

The code has in-process Caffeine caches (gateway credentials, dashboard identity, analytics, webhook secrets). Caffeine loads each key only once at a time, which gives single-flight per pod. **Jitter and early refresh are not implemented.** Merchant config, the hottest data, is refreshed by events, not TTL. So the residual risk is a mass expiry of credential caches after a restart, bounded by single-flight and the 200 ms lookup timeout.

**Decision:** document, don't build. **Revisit** if merchant-service sees synchronized load spikes every TTL period (5 min).

## 5. Contract testing: schema validation, not consumer-driven contracts
The brief named Pact or Spring Cloud Contract. Instead:
- every provider's responses are validated against the OpenAPI document (`OpenApiContract`, used in 11 test classes), and every consumer's stubs against the same document;
- events are governed by Avro FULL_TRANSITIVE compatibility, enforced before deploy (`registerSchemas`).

**Why:** one repository and one release train (ADR-0028 §3). A consumer-driven broker mainly solves independent release timing, which we don't have. The OpenAPI files are the contract, and both sides test against them.

**Gave up:** the provider can't see which fields consumers actually use, so a safe removal is hard to prove. **Revisit** when services release independently: Pact with a broker, starting with the gateway → payment-service API.

## 6. Feature flags: not built (not yet justified)
The brief asks for "feature flags and config management".

**Config management exists:**
- Spring configuration with environment overrides;
- Helm values per environment;
- secrets through External Secrets and KMS;
- per-merchant runtime policy (fraud thresholds, fallback mode) changed through the dashboard without a deploy. These business switches are what operators actually need during incidents.

**Release flags are not built.** With one release train, `helm --atomic` and an automatic rollback, a flag service would add a runtime dependency and a second release mechanism without a current use. **Revisit** together with canary releases (roadmap): OpenFeature with flagd, evaluated in-process so a flag outage can't block payments.

## 7. Static analysis gates the build
- SpotBugs runs on production code in every Java module as part of `check`, so `./gradlew build` and CI fail on findings.
- The first run reported about 540 findings. Most were "may expose internal representation" on records, injected beans and generated Avro classes; those are excluded, with the reason written in `config/spotbugs/exclude.xml`.
- The 19 findings worth reading were fixed, not suppressed:
  - 5 nullable `TransactionTemplate` results are now explicit;
  - 7 validating constructors are now in final classes;
  - 2 default-charset uses now name the charset.
- **Gave up:** SonarQube. It needs a server, and its main extra (dashboards, debt tracking) isn't a gate.

Together with `javac -Werror`, ESLint and strict TypeScript, Trivy, `npm audit`, kubeconform, promtool and actionlint, every artifact type has a static check in CI.

## 8. Seed data through the real flows
`tools/stack.sh seed [n]` runs the full-stack journey and then sends `n` signed payments. It onboards through Keycloak and the admin API and creates the API key in the UI, so seed data takes the same paths as production data. It does not insert SQL, which would bypass the outbox, CDC and the ledger.
