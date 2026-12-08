# ADR-0017: Internal synchronous calls use REST/JSON, not gRPC

- **Status:** Accepted
- **Date:** 2026-12-04

## Context
Synchronous service-to-service calls are few:
- payment → fraud: **5,000/s**, ~1 KB payloads, 100 ms budget;
- payment → ledger: payout reservations, rare;
- gateway/notification → merchant-service: secret and config fetches, mostly cached.

Everything else is asynchronous over Kafka (Avro).

## Options considered

| Option | Pros | Cons |
| --- | --- | --- |
| **REST/JSON over HTTP/1.1 keep-alive** (Spring `RestClient`, JDK HTTP client), contracts in OpenAPI | One toolchain with the public API; curl-debuggable; any L4/L7 load balancer works; serialising ~1 KB JSON costs tens of microseconds | Larger payloads than binary; no built-in deadline propagation |
| gRPC (Protobuf over HTTP/2) | Compact, typed stubs, streaming, deadline propagation | A **second** schema language next to Avro and OpenAPI; HTTP/2 long-lived connections need L7/client-side load balancing; harder manual debugging. Its payoff (much higher call volume or streaming) doesn't apply to one 5k/s call |

## Decision
**REST/JSON** with internal OpenAPI specs (`contracts/openapi/internal/*.yaml`), generated clients and server interfaces, and **Spring Cloud Contract** consumer-driven contract tests between caller and provider. Deadlines are enforced by client timeouts (ADR-0016) and passed as an `X-Request-Deadline` header that the callee uses to abandon work that can no longer be useful.

## Consequences
- Positive: fewer technologies; consistent tooling and contract testing for public and internal APIs.
- **Gave up:** a few milliseconds and some CPU per fraud call compared with gRPC, plus built-in deadline propagation.

## Revisit when
Profiling shows serialisation or connection handling above 5% of fraud-call latency, or we need streaming between services.
