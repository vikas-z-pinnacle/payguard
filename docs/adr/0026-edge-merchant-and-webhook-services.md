# ADR-0026: Gateway as a small Spring MVC proxy; merchant secrets, webhook delivery and BFF details

- **Status:** Accepted. Refines ADR-0016 §4 (gateway implementation), ADR-0013 (secret handling, BFF) and ADR-0006 (webhook retries).
- **Date:** 2026-12-05

## Context
Phase 5 built merchant-service, notification-service and api-gateway. The tests ran against real PostgreSQL, Redis and Kafka; WireMock played the merchant endpoints, upstream services and an OIDC provider running the full authorization-code flow.

## Decisions

### 1. The gateway is our own small proxy on Spring MVC, not Spring Cloud Gateway
ADR-0016 chose Spring Cloud Gateway Server Web MVC. In practice:
- Every gateway behaviour is custom:
  - HMAC verification over the raw body;
  - the OIDC BFF and membership-based tenant selection;
  - internal-JWT minting;
  - Redis rate limiting with a per-pod fallback;
  - priority load shedding.
- Spring Cloud's 2025.0 line (the one for Boot 3.5) has stopped at 2025.0.3. The current 2025.1 line targets Boot 4, so adopting it now would add a release train we must migrate soon.
- SSE must stream through the gateway unbuffered.

**What it is instead:**
- `GatewayController` runs the edge pipeline, `RouteTable` is an explicit allow-list of routes, and `UpstreamProxy` forwards with the JDK HttpClient.
- The proxy uses HTTP/1.1 on virtual threads, flushes per chunk for event streams, follows no redirects, and forwards request headers from an allow-list only.

**Trade-off:** we own proxy correctness. The tests cover it:
- hop-by-hop headers;
- client `X-PayGuard-*` headers stripped;
- traversal paths refused;
- 502/504 mapping;
- SSE.

**Revisit** if routing needs grow, such as weighted canaries or per-route retries. Mesh-level traffic splitting (Linkerd) covers canaries today.

### 2. Gateway pipeline order
Merchant API requests go through:
1. route lookup;
2. body limit (1 MB);
3. header parse;
4. ±300 s timestamp check;
5. credential lookup;
6. constant-time signature check;
7. key status and merchant status;
8. **nonce last**, so unauthenticated clients can't burn other keys' nonces;
9. token-bucket rate limit;
10. load shedding;
11. internal JWT;
12. proxy.

- Every authentication failure returns the same `401 unauthorized`; the reason goes only to the `payguard.audit` log.
- If merchant-service is unreachable and nothing is cached, the gateway answers 503, never 401.
- Negative caching (30 s) stops random key ids from hammering merchant-service.
- Revocation: a broadcast consumer of `merchants.merchant.state.v1` drops cached credentials within seconds. The test sees a revoked key rejected well before the 5-minute cache TTL.

### 3. Dashboard BFF
- **Login:** Spring Security OAuth2 login (authorization code; PKCE by default). Sessions live in Redis (Spring Session) behind `PG_SESSION`, which is HttpOnly and SameSite=Strict.
- **Session lifetime:** 30-minute idle timeout, plus an 8-hour absolute limit checked on every request. Logout deletes the session.
- **CSRF:** double-submit, with the `PG_CSRF` cookie sent back as the `X-CSRF-Token` header. The plain (non-XOR) handler is used because the SPA echoes the cookie value. A small filter forces Spring Security 6's lazy token to be written as a cookie.
- **Unauthenticated SPA API calls** get `401` problem JSON, not a login redirect.
- **Roles:**
  - Platform roles come from the ID-token claim `payguard_roles`, where the IdP enforces MFA.
  - Merchant roles come from merchant-service memberships (new internal endpoint `GET /internal/v1/members/{subject}/merchants`, cached 60 s).
- **Active merchant:** `merchant_id` if the user is a member of it, otherwise their first membership. Ops users get the all-zero tenant plus their platform role, and services apply the cross-tenant rules.
- **Token denylist dropped:** the `deny:jti` key in the Redis catalog is unnecessary, because tokens never leave the BFF. Deleting the session is sufficient.

### 4. merchant-service secrets
- **Envelope encryption:** AES-256-GCM, with a fresh data key per secret wrapped by a key-encryption key (KEK).
  - The KEK id is stored inside the blob, so a KEK rotation keeps old secrets readable.
  - The row context (`api_key:<id>`, `webhook_endpoint:<id>`, `bank_account:<id>`) is bound as AAD, so a ciphertext copied into another row fails to decrypt.
  - `LocalKeyring` takes its KEKs from configuration; Phase 7 swaps in a KMS adapter behind the same `Keyring` port.
- **Secret formats:**
  - API secret: `sk_` + 256 random bits, base64url; the HMAC key is its UTF-8 bytes.
  - Signing secret: `whsec_` + 256 bits.
  - Both are shown once, with `Cache-Control: no-store`.
- **Webhook endpoints are soft-deleted** (V2 migration adds `DELETED` and `deleted_at`). The audit trail stays, `merchant_app` keeps no DELETE grant, and a tombstone goes to the compacted topic (`OutboxWriter.appendTombstone`).
- **Revoked keys stay in `MerchantState.revoked_api_key_ids` for 24 h**, so gateways that restart still drop them.
- **Audit events** use a name-based UUID of the actor as the outbox aggregate id, which keeps the catalog's "key = actor" ordering.

### 5. Webhook delivery
- **Fan-out:**
  - One stored body per event (keyed by event id).
  - One delivery per (event, endpoint), with id `uuidv7_derived(event_id, endpoint_id)`, so replays are no-ops.
  - Events with no subscribed endpoint store nothing.
- **Dispatch:**
  - Claims use `FOR UPDATE SKIP LOCKED` with a 60 s lease and are sent on virtual threads.
  - At most 10 requests are in flight per endpoint **per pod**; a cluster-wide limit would need Redis and wasn't worth it at this scale.
  - Expired leases are re-queued, so delivery is at-least-once.
  - Writes after sending are guarded by status *and* attempt number, so a worker whose lease expired can't overwrite a newer attempt.
- **Schedule:**
  - Retries back off 1 m, 5 m, 30 m, 2 h, 6 h, 12 h, then every 24 h, each with ±10 % jitter, until 72 h after the event.
  - After 5 consecutive failures an endpoint's circuit opens for 1, 2, 4 … minutes (capped at 1 h).
  - A merchant can resend from the dashboard at any time.
- **Our failures don't use up merchant retries.** If signing secrets can't be fetched from merchant-service, the claim is released and retried in 5 s without counting an attempt. A test flake exposed this: a cold-start timeout was being charged to the merchant as a failed delivery.
- **SSRF protection:**
  - Apache HttpClient 5 with a DNS resolver that refuses any non-public address, so the IP checked is the IP connected to and DNS rebinding can't slip in.
  - https only, no redirects, at most 1 KB of the response read.
  - `allow-private-networks` exists for local development and tests only.
- **Live/test mode in webhooks:** events don't carry a mode, so `livemode` comes from the deployment. The sandbox deployment, which serves test keys, sets `PAYGUARD_LIVEMODE=false`.
- **Card expiry:** `CardDetails` gained optional `exp_month` and `exp_year` (backward compatible, default null) so webhook `Payment` objects match the REST shape.

### 6. Payouts use merchant-service for bank accounts
payment-service's `MerchantBankAccounts` replaces the Phase 3 stub:
- 200 ms timeout, 2 jittered retries;
- otherwise a retryable `503 dependency_unavailable`.

The lookup happens before the idempotency key is claimed, so an outage leaves nothing behind and the merchant's retry with the same key succeeds.

### 7. Docker-backed test suites run one at a time
A shared Gradle build service (`DockerTestSlot`) lets only one Testcontainers test task run at a time; compilation stays parallel. Seven services starting containers at once overloaded a developer's Docker host, causing container start timeouts and latency-sensitive tests to flake.

## Known gaps
| Gap | Phase |
| --- | --- |
| KMS-backed keyring (the local AES keyring is the stand-in) | 7 |
| Auto-disabling endpoints that keep failing (merchant-service status `DISABLED_FAILING`); today only the circuit breaker pauses them | 7 |
| Adaptive (gradient) concurrency limits in the gateway; a fixed per-upstream limit for now | 7 (load tests) |
| Member management API (invite and remove users); onboarding creates the first admin | 6 |
| Review-queue routes (`/dashboard/v1/reviews`) | 6 |
| Partition-ahead job for `webhook_*` and `outbox` tables (SQL functions exist) | 7 |
