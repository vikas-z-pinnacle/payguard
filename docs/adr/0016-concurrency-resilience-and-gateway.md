# ADR-0016: Virtual threads with explicit bulkheads; Resilience4j policies; Spring Cloud Gateway (MVC)

- **Status:** Accepted
- **Date:** 2026-12-04

## Context
Most PayGuard services spend their time waiting: payment-service on fraud scoring and the acquirer (~1,250 requests in flight at peak), notification-service on merchant servers (up to ~37k in flight). With one platform thread per request, that means huge thread pools or a reactive rewrite. Java 21 virtual threads make blocking code cheap, but they also remove the thread pool, which used to act as an *implicit* concurrency limit.

## Decisions

### 1. Virtual threads where the work is I/O-bound
`spring.threads.virtual.enabled=true` in api-gateway, payment-service, merchant-service, notification-service, analytics-api and ledger-service (Kafka listener containers use a virtual-thread executor). fraud-service also enables them (it mostly waits on Redis); its CPU-bound model scoring is a small, bounded slice of each request.

**Caveats we manage:**
- **Pinning:** on Java 21, a virtual thread blocked inside `synchronized` pins its carrier thread (fixed in Java 24, JEP 491). The Postgres JDBC driver (42.6+), Lettuce and the JDK HTTP client use `java.util.concurrent` locks. Load tests run with `-Djdk.tracePinnedThreads=short` and fail on pinning in hot paths.
- **ThreadLocal-heavy libraries:** avoid per-request ThreadLocal caches.

### 2. Explicit bulkheads replace thread-pool limits
Every downstream dependency gets a **semaphore bulkhead**, and the **connection pools are the real limits**:

| Dependency (caller) | Timeout | Retries | Circuit breaker | Bulkhead (max concurrent) |
| --- | --- | --- | --- | --- |
| fraud-service (payment) | 150 ms | **0** (the budget can't afford a retry; fallback policy instead) | open at 50% failures or slow calls > 120 ms over 10 s, min 100 calls; half-open after 5 s | 400 per pod |
| Acquirer (payment) | 2 s connect + read (real acquirers) | **0** (not idempotent from our side; timeouts resolved by status query) | per acquirer, open at 30% over 30 s | 300 per pod |
| ledger reservation (payment, payouts only) | 500 ms | 2, jittered backoff (idempotent by payout id) | standard | 50 |
| merchant-service config/secret fetch (gateway, notification) | 200 ms | 2, jittered | standard | 100 |
| Redis (all) | 50 ms command timeout | 1 | per cluster | client pool |
| Postgres (all) | 2 s statement timeout | 0 (callers retry whole use cases) | — | HikariCP pool ≈ 20/pod |
| Merchant webhook endpoints (notification) | 5 s | business schedule (ADR-0006) | per endpoint | **10 concurrent per endpoint**, 2,000 per pod |

Retries use **exponential backoff with full jitter** and only on idempotent operations. The fallbacks for fraud and Redis are defined in ADR-0003 and ADR-0008.

### 3. Rate limiting and load shedding
- **Rate limiting** (gateway, per API key and route): Redis token bucket in a Lua script (atomic refill + take). `429` with `Retry-After` and `RateLimit-*` headers.
- **Load shedding** (gateway): adaptive concurrency limit per upstream (gradient algorithm: the limit drops as latency rises). Over the limit → `503` + `Retry-After` **before** queuing.
- **Priority under overload:** payment create/capture/refund > reads > dashboard/analytics. Dashboard traffic is shed first.

### 4. Gateway implementation: Spring Cloud Gateway **Server Web MVC**

| Option | Pros | Cons |
| --- | --- | --- |
| Spring Cloud Gateway (WebFlux) | Most mature SCG variant at high RPS | Reactive programming model only here; every filter (HMAC, Redis, OAuth2 BFF) must be non-blocking; a second paradigm for the team |
| **SCG Server Web MVC + virtual threads** | Same blocking model as every other service; filters are plain Java; first-class Spring Security OAuth2 client for the BFF | Newer than the WebFlux variant; may need a few more pods for the same RPS |
| Envoy / Kong + external auth service | Very high performance at the proxy | HMAC verification, BFF and tenant-token minting become an external-authorisation service: an extra hop on every request |

**SCG Server Web MVC.** Sized at ~2,500 rps per 2-vCPU pod (capacity §6), validated by load test in Phase 7.

## Consequences
- Positive: simple blocking code at high concurrency; every overload scenario has an explicit limit and an explicit response (429/503/fallback) instead of queueing until timeouts.
- Negative: bulkhead and pool sizes need tuning from load tests; pinning must be watched until we move to Java 25 LTS.
- **Gave up:** reactive back-pressure end to end (we use explicit limits instead).

## Revisit when
Gateway p99 overhead > 15 ms at peak, or per-pod throughput < 1,500 rps → re-evaluate the WebFlux variant or Envoy with an auth sidecar.
