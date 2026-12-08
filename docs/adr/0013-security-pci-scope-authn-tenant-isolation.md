# ADR-0013: Security model: PCI scope reduction, HMAC API keys, OIDC with a BFF, layered tenant isolation

- **Status:** Accepted
- **Date:** 2026-12-04

## Context
PayGuard moves money for many tenants. The main threats:
- card data exposure (PCI DSS);
- one merchant reading or acting on another's data;
- stolen merchant credentials;
- forged or replayed API requests;
- forged webhooks to merchants;
- OWASP Top 10 classes in the API and dashboard.

## Decisions

### 1. PCI DSS: stay out of the cardholder-data environment (CDE)
- **No raw PAN or CVV ever enters PayGuard.** Merchants tokenise cards client-side with a PCI DSS Level 1 vault; we receive a vault token, BIN, last 4, expiry and a **card fingerprint** (a keyed hash computed by the vault). The fingerprint drives fraud velocity features without the PAN.
- The acquirer connector sends the vault token; the acquirer detokenises.
- Request validation rejects anything that looks like a PAN (Luhn-valid 13–19 digit sequences) in **any** field, including metadata, and never logs the offending value. This is defence against merchants pasting card numbers into free-text fields.
- **Trade-off:** we depend on a vault provider (cost, a network hop on the merchant side). If PayGuard must accept raw PAN (requirements question 1), we add a segmented tokenisation service as the only CDE component.

### 2. Merchant API authentication: HMAC-signed requests
- Header: `Authorization: PG1-HMAC-SHA256 keyId=<id>, ts=<unix>, nonce=<uuid>, sig=<base64>`.
- `sig = HMAC-SHA256(secret, method \n path \n sorted-query \n ts \n nonce \n hex(SHA-256(body)))`.
- Gateway verification:
  1. `ts` within ±300 s;
  2. constant-time signature compare;
  3. nonce unseen (`SET nonce:{keyId}:{nonce} NX EX 600` in redis-core). If Redis is down, the nonce check is skipped: replay of a `POST` is still blocked by idempotency, and replaying a `GET` reveals nothing new to the attacker.
- **Why HMAC rather than a bearer secret:** the secret never travels, so it can't leak via TLS-terminating proxies, logs or request dumps; tampering with the body is detected.
- **Cost:** the secret must be stored *recoverably*. It is encrypted with a KMS-managed key (envelope encryption) in merchant-service, decrypted only there, and served to the gateway over mTLS with a 5-minute in-memory cache.
- Keys have scopes (`payments:write`, `payouts:write`, `read`), can be rotated with an overlap window, and are revoked by event (`merchants.merchant.state.v1` invalidates gateway caches within seconds).

### 3. Dashboard authentication: OIDC with the gateway as Backend-for-Frontend (BFF)
- Keycloak (OIDC; swappable for any OIDC IdP). Authorization Code + PKCE, performed by the **gateway** (Spring Security OAuth2 client).
- The browser gets only an `HttpOnly; Secure; SameSite=Strict` session cookie. **Tokens never reach JavaScript**, which removes token theft via XSS, per the OAuth 2.0 for Browser-Based Apps guidance.
- Sessions live in redis-core (Spring Session), 8 h absolute and 30 min idle timeout. Logout and admin revocation delete the session and denylist the token `jti` until expiry. MFA is enforced in Keycloak for ops roles.
- CSRF: SameSite=Strict plus a double-submit token on state-changing requests.

### 4. Service-to-service trust
- **mTLS between all pods** via Linkerd (automatic certificate rotation; no code changes).
- The gateway mints a short-lived (60 s) **internal JWT** carrying `merchant_id`, `roles`, `subject` and `auth_type`, signed with a key only the gateway holds.
- Services trust identity **only** from that token, never from plain headers. Client-supplied `X-PayGuard-*` headers are stripped at the edge.

### 5. RBAC and tenant isolation (defence in depth)

| Role | Scope |
| --- | --- |
| `PLATFORM_ADMIN` | All tenants, configuration; MFA; every action audited |
| `OPS_ANALYST` | Read all tenants, review fraud cases; every cross-tenant read audited |
| `MERCHANT_ADMIN` | Own tenant: users, keys, webhooks, payouts |
| `MERCHANT_DEVELOPER` | Own tenant: keys (non-production), webhooks, logs |
| `MERCHANT_ANALYST` | Own tenant: read-only analytics |

Isolation is enforced at **every layer**, so one bug doesn't expose another tenant:
1. **Gateway:** tenant comes only from the verified credential.
2. **Application:** a `TenantContext` from the internal JWT. Every repository method requires a `MerchantId` parameter (enforced by ArchUnit tests).
3. **Postgres row-level security:** policies `merchant_id = current_setting('app.merchant_id')::uuid`; each transaction runs `SET LOCAL app.merchant_id`. The application role is not the table owner, so RLS applies. Ops access uses a separate audited policy.
4. **ClickHouse:** mandatory merchant predicate in the query builder plus a row policy (ADR-0011).
5. **Redis and Kafka:** keys include the merchant; consumers carry the tenant through events.

### 6. Encryption, secrets and audit
- **In transit:** TLS 1.3 at the edge (HSTS), mTLS inside, TLS to all managed data stores.
- **At rest:** KMS-encrypted volumes and backups for Postgres, Kafka, Redis and ClickHouse. Application-level envelope encryption for API-key secrets, webhook secrets and customer email/phone (with a keyed hash column for lookups).
- **Secrets:** AWS Secrets Manager → External Secrets Operator → Kubernetes secrets mounted as files. Nothing in images, Git or env files. Secret scanning in CI.
- **Audit log:**
  - What is recorded: every authentication, authorisation failure, key and webhook change, payout, refund and ops cross-tenant read.
  - Where it goes: an append-only `audit.event.events.v1` topic → ClickHouse (searchable) + WORM object storage (1 year+).

### 7. OWASP Top 10 (main mitigations; full checklist in Phase 7)
- **Broken access control:** layered tenant checks above, deny by default, IDs never trusted without an ownership check.
- **Injection:** parameterised SQL only (JdbcClient named parameters), query builder for ClickHouse, Bean Validation + OpenAPI schema validation at the gateway.
- **Cryptographic failures:** TLS 1.3, AES-GCM via KMS data keys, no custom crypto.
- **SSRF** (merchant-supplied webhook URLs are the main vector):
  - HTTPS only, public DNS only;
  - resolved IPs checked against private, link-local and metadata ranges at **connect time** (prevents DNS rebinding);
  - egress through a dedicated proxy.
- **Security misconfiguration:** hardened images (distroless, non-root, read-only file system), CIS-benchmarked cluster, image scanning.
- **Vulnerable components:** dependency and container scanning in CI, with a block on critical findings.
- **Authentication failures:** HMAC + nonce, MFA for ops, rate-limited login, session timeouts.
- **Logging/monitoring failures:** the audit log above plus security alerts.

### 8. Webhook signatures (what merchants verify)
- Header: `PayGuard-Signature: t=<unix>,v1=<hex HMAC-SHA256(endpoint_secret, t + "." + raw_body)>`.
- Merchants should reject a webhook older than 5 minutes.
- Secrets are per endpoint and can be rotated with a dual-signature window (`v1=` twice).

## Consequences
- Positive: PCI scope limited to SAQ-level controls for PayGuard core; credential theft impact bounded (scoped keys, short sessions, no tokens in the browser); tenant isolation survives a single-layer bug.
- Negative: recoverable merchant secrets need careful KMS controls; Linkerd and Keycloak to operate; BFF ties dashboard sessions to the gateway.
- **Gave up:** the simplicity of bearer API keys, and of a pure SPA token flow.
