# 06 — Sequence Diagrams

The four flows the brief requires. Participants: M = merchant backend, G = api-gateway, R = redis-core, P = payment-service, F = fraud-service, A = acquirer, PDB = payments Postgres, K = Kafka, L = ledger-service, N = notification-service.

## 1. Create payment: happy path (automatic capture)

```mermaid
sequenceDiagram
  autonumber
  participant M as Merchant
  participant G as api-gateway
  participant R as redis-core
  participant P as payment-service
  participant F as fraud-service
  participant PDB as Postgres (payments)
  participant A as Acquirer
  participant K as Kafka
  participant L as ledger-service
  participant N as notification-service

  M->>G: POST /v1/payments (HMAC, Idempotency-Key)
  G->>G: verify signature (cached key), ts ±300 s
  G->>R: nonce SET NX · token bucket (Lua)
  G->>P: forward + internal JWT (merchant, scopes)
  P->>P: verify vault JWS metadata (card attributes)
  P->>R: idempotency_claim → CLAIMED
  P->>F: POST /internal/v1/scores (150 ms timeout)
  F->>F: velocity.lua ×4 (card, IP, device, email) + rules + model
  F--)K: FraudDecisionMade (best effort)
  F-->>P: APPROVE, score 12
  P->>PDB: BEGIN; INSERT payments(AUTHORIZING); INSERT idempotency_keys; COMMIT
  P->>A: sale(token, amount, ref = payment_id)
  A-->>P: approved, acquirer_reference
  P->>PDB: BEGIN; UPDATE … CAPTURED WHERE version=0; INSERT status_history; INSERT outbox ×2; COMMIT
  P->>R: idempotency_complete (payment, 201)
  P-->>G: 201 Payment {status: captured}
  G-->>M: 201
  PDB--)K: Debezium: PaymentAuthorized, PaymentCaptured (key payment_id)
  K--)L: PaymentCaptured → journal entry "capture" (deterministic id)
  K--)N: schedule delivery per subscribed endpoint
  N->>M: POST webhook (PayGuard-Signature) → 200
```

## 2. Fraud decline

```mermaid
sequenceDiagram
  autonumber
  participant M as Merchant
  participant G as api-gateway
  participant P as payment-service
  participant F as fraud-service
  participant PDB as Postgres (payments)
  participant K as Kafka

  M->>G: POST /v1/payments
  G->>P: forward
  P->>F: score
  F-->>P: DECLINE, score 93, reasons [velocity_cards_per_ip_10m, country_mismatch]
  Note over P: No acquirer call: nothing to void, no money moved
  P->>PDB: BEGIN; INSERT payments(DECLINED, decline_code=fraud_declined); INSERT idempotency_keys; INSERT outbox(PaymentDeclined); COMMIT
  P-->>G: 201 Payment {status: declined, decline_code: fraud_declined, risk.score: 93}
  G-->>M: 201
  PDB--)K: PaymentDeclined (decline_source=FRAUD)
  Note over K: analytics counts a fraud decline; dashboard raises a fraud alert; webhook payment.declined
```

**If fraud-service is down** (timeout or circuit open): the merchant's fallback policy decides. In the default `THRESHOLD` mode, amounts ≤ 200.00 proceed as `unscored=true` (re-scored asynchronously) and larger amounts are declined with `decline_code=risk_unavailable`.

## 3. Failure with compensation

Two failure paths: the acquirer outcome is unknown, or a business rule later rejects the ledger posting.

```mermaid
sequenceDiagram
  autonumber
  participant P as payment-service
  participant PDB as Postgres (payments)
  participant A as Acquirer
  participant J as recovery job
  participant K as Kafka
  participant L as ledger-service

  Note over P,A: (a) crash or timeout after the acquirer approved
  P->>PDB: INSERT payments(AUTHORIZING) · COMMIT
  P->>A: sale(ref = payment_id)
  A-->>P: approved
  P-xP: process dies before final COMMIT
  J->>PDB: SELECT … WHERE status = 'AUTHORIZING' AND age > 30 s (partial index)
  J->>A: GET status(ref = payment_id)
  A-->>J: approved, acquirer_reference
  J->>PDB: UPDATE → CAPTURED (version check) + outbox events · COMMIT
  Note over J: Payment is late, never lost. The merchant's retry with the same<br/>Idempotency-Key returns this payment (unique key in idempotency_keys)

  Note over K,L: (b) ledger rejects the capture (merchant frozen)
  K--)L: PaymentCaptured
  L->>L: business rule: merchant account FROZEN
  L--)K: LedgerPostingRejected(reason=merchant_frozen) via outbox
  K--)P: LedgerPostingRejected
  P->>A: refund(ref = payment_id, full amount)
  A-->>P: refunded
  P->>PDB: UPDATE → REVERSED + outbox(PaymentReversed) · COMMIT
  K--)L: PaymentReversed → no capture entry exists, nothing to reverse (idempotent)
  Note over P: Merchant receives webhook payment.reversed
```

## 4. Webhook retry with back-off, exhaustion and recovery

```mermaid
sequenceDiagram
  autonumber
  participant K as Kafka
  participant N as notification-service
  participant NDB as Postgres (notifications)
  participant MS as merchant-service
  participant M as Merchant endpoint

  K--)N: PaymentCaptured (event_id E)
  N->>NDB: INSERT webhook_events(E) ON CONFLICT DO NOTHING
  N->>NDB: INSERT webhook_deliveries(id = derived(E, endpoint)) ON CONFLICT DO NOTHING
  loop scheduler, every 200 ms
    N->>NDB: claim due deliveries (FOR UPDATE SKIP LOCKED, 30 s lease)
    N->>MS: signing secret (cached ≤ 5 min)
    N->>M: POST (PayGuard-Signature, 5 s timeout)
    alt 2xx
      N->>NDB: status SUCCEEDED, attempt logged
    else timeout / 5xx / connection error
      N->>NDB: FAILED_RETRYING, next_attempt_at = now + backoff(attempt) ± 20 % jitter
    end
  end
  Note over N: Back-off: 10 s, 1 m, 5 m, 30 m, 2 h, 6 h, 12 h, 24 h, 24 h (≈ 72 h total)
  N->>NDB: after the last attempt: EXHAUSTED (dead letter) + WebhookDeliveryAttempted(EXHAUSTED)
  Note over N,M: endpoint_health: 100 consecutive failures over ≥ 24 h → endpoint DISABLED_FAILING,<br/>merchant e-mailed. Per-endpoint concurrency cap (10) + circuit stops one bad endpoint<br/>from consuming the worker pool (webhook-storm protection)
  M->>N: merchant fixes server, clicks "Resend" in dashboard
  N->>NDB: next_attempt_at = now, status PENDING → delivered on next scheduler pass
```
