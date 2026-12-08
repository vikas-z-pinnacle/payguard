# 04 — Payment, Refund and Payout State Machines

These states are the contract between the API, the database (`CHECK` constraints), the events and the dashboard. A transition not listed here is a bug and is rejected by the domain model.

## Payment

```mermaid
stateDiagram-v2
  [*] --> AUTHORIZING: POST /v1/payments<br/>(fraud APPROVE or REVIEW,<br/>write-ahead row)
  [*] --> DECLINED: fraud DECLINE<br/>(no acquirer call)
  AUTHORIZING --> CAPTURED: acquirer approves (sale)<br/>capture_method=automatic
  AUTHORIZING --> AUTHORIZED: acquirer approves<br/>capture_method=manual
  AUTHORIZING --> REQUIRES_REVIEW: acquirer approves (auth only)<br/>fraud decision=REVIEW
  AUTHORIZING --> DECLINED: acquirer declines
  AUTHORIZING --> FAILED: acquirer error (definitive)
  REQUIRES_REVIEW --> CAPTURED: ops approve<br/>(automatic capture)
  REQUIRES_REVIEW --> AUTHORIZED: ops approve<br/>(manual capture)
  REQUIRES_REVIEW --> CANCELED: ops reject → void
  AUTHORIZED --> CAPTURED: POST …/capture
  AUTHORIZED --> CANCELED: POST …/cancel or 7-day expiry → void
  CAPTURED --> PARTIALLY_REFUNDED: refund < remaining
  CAPTURED --> REFUNDED: refund = remaining
  PARTIALLY_REFUNDED --> PARTIALLY_REFUNDED: further partial refund
  PARTIALLY_REFUNDED --> REFUNDED: refund = remaining
  CAPTURED --> REVERSED: LedgerPostingRejected<br/>(compensation: refund at acquirer)
  DECLINED --> [*]
  FAILED --> [*]
  CANCELED --> [*]
  REFUNDED --> [*]
  REVERSED --> [*]
```

| State | Meaning | Terminal | Money held at acquirer |
| --- | --- | --- | --- |
| `AUTHORIZING` | Write-ahead record; acquirer call in flight or outcome unknown. Recovery job resolves rows older than 30 s by querying the acquirer by payment id | No | Unknown |
| `REQUIRES_REVIEW` | Authorised (funds held) but capture blocked until an ops analyst decides. Auto-reject (void) after 24 h | No | Yes |
| `AUTHORIZED` | Authorised, waiting for merchant capture. Auto-void after 7 days | No | Yes |
| `CAPTURED` | Funds captured; ledger posts `capture` entry | No | Captured |
| `PARTIALLY_REFUNDED` | ≥ 1 successful refund, remaining > 0 | No | Captured |
| `REFUNDED` | Fully refunded | Yes | — |
| `DECLINED` | Declined by fraud (`decline_code=fraud_declined`) or acquirer | Yes | No |
| `FAILED` | Technical failure with a definitive "not authorised" from the acquirer | Yes | No |
| `CANCELED` | Authorisation voided (merchant, expiry, or review rejection) | Yes | Released |
| `REVERSED` | Compensated after a ledger business rejection | Yes | Refunded |

**Invariants** (domain model + database `CHECK`s):
- `0 ≤ amount_refunded ≤ amount_captured ≤ amount`.
- `amount_captured > 0` ⇔ state ∈ {CAPTURED, PARTIALLY_REFUNDED, REFUNDED, REVERSED}.
- Every update is optimistic: `UPDATE … SET …, version = version + 1 WHERE id = :id AND version = :expected`. 0 rows updated → reload and re-evaluate (concurrent capture vs cancel, two refunds at once).

**Partial capture:** `amount_to_capture ≤ amount`. The uncaptured remainder is released at the acquirer.

## Refund

```mermaid
stateDiagram-v2
  [*] --> PENDING: POST /v1/refunds (payment remaining ≥ amount, reserved via payment version check)
  PENDING --> SUCCEEDED: acquirer confirms
  PENDING --> FAILED: acquirer rejects
  SUCCEEDED --> [*]
  FAILED --> [*]
```

The payment's `amount_refunded` is increased **when the refund is created** (in the same transaction as the refund row, with the payment version check), so two concurrent refunds can't exceed the captured amount. A `FAILED` refund gives the amount back.

## Payout

```mermaid
stateDiagram-v2
  [*] --> PENDING: POST /v1/payouts → ledger reservation succeeds (sync)
  PENDING --> IN_TRANSIT: sent to bank rail (daily batch)
  PENDING --> CANCELED: merchant cancels before batch → reservation released
  IN_TRANSIT --> PAID: bank confirms
  IN_TRANSIT --> FAILED: bank returns → reservation released
  PAID --> [*]
  FAILED --> [*]
  CANCELED --> [*]
```

If the ledger reservation fails (insufficient available balance), the API returns `422 insufficient_balance` and **no payout is created**. Payout records exist only for money that was actually reserved.

## Events emitted per transition

Each payment emits **exactly one outcome event**: `PaymentAuthorized`, `PaymentRequiresReview`, `PaymentDeclined` or `PaymentFailed`. Later events describe what happened afterwards. Analytics counts attempts and approvals from outcome events only, so nothing is double-counted.

| Transition | Event (topic `payments.payment.events.v1`) | Webhook type |
| --- | --- | --- |
| → AUTHORIZED / → CAPTURED (approved) | `PaymentAuthorized` | `payment.authorized` |
| → REQUIRES_REVIEW | `PaymentRequiresReview` | `payment.requires_review` |
| → DECLINED | `PaymentDeclined` | `payment.declined` |
| → FAILED | `PaymentFailed` | `payment.failed` |
| → CAPTURED | `PaymentCaptured` (after `PaymentAuthorized` in the same transaction for automatic capture) | `payment.captured` |
| → CANCELED | `PaymentCanceled` | `payment.canceled` |
| refund SUCCEEDED | `RefundSucceeded` (+ payment state change) | `refund.succeeded` |
| refund FAILED | `RefundFailed` | `refund.failed` |
| → REVERSED | `PaymentReversed` | `payment.reversed` |
| payout transitions | `PayoutRequested`, `PayoutPaid`, `PayoutFailed`, `PayoutCanceled` (topic `payments.payout.events.v1`) | `payout.*` |
