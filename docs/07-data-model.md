# 07 — Data Model

Database-per-service (ADR-0004). Migrations:
- `libs/common-db/src/main/resources/db/common` (shared helpers);
- `services/*/src/main/resources/db/migration` (Flyway);
- `analytics/clickhouse/migrations` (ClickHouse).

All are verified by `tools/verify-postgres.sh` and `tools/verify-clickhouse.sh`.

## Shared conventions (PostgreSQL)

| Convention | Rule |
| --- | --- |
| Primary keys | UUIDv7 (time-ordered). API exposes them as `pay_` + 32 hex digits, etc. |
| Partitioning | `PARTITION BY RANGE (id)` on UUIDv7 bounds, monthly for money tables, daily for outbox and webhook tables (ADR-0022) |
| Idempotent writes | Deterministic `uuidv7_derived(source, discriminator)` ids where a replay must collide (ledger entries, webhook deliveries) |
| Money | `bigint` minor units + `char(3)` ISO currency. Invariants as `CHECK` constraints |
| Concurrency | `version integer` + conditional `UPDATE … WHERE version = :expected` (optimistic locking) |
| Tenancy | `merchant_id` on every tenant row; RLS policy `merchant_id = app_current_merchant() OR app_cross_tenant()`; unset context = no rows |
| Roles | `<svc>_owner` runs migrations (bypasses RLS as owner); `<svc>_app` runtime (RLS applies, no TEMP, no DELETE on money tables); `debezium` reads outbox |
| Timeouts | `statement_timeout` 2 s (ledger 5 s), `idle_in_transaction_session_timeout` 10 s |

## payment-service (`payments` database)

| Table | Partitioning | Purpose | Key constraints |
| --- | --- | --- | --- |
| `payments` | monthly by id | Payment aggregate | status set, amount ordering, captured⇔state, card format, fraud range |
| `idempotency_keys` | none (purged after 7 d) | DB guarantee for Idempotency-Key | PK (merchant_id, idempotency_key) |
| `payment_status_history` | monthly by id | Audit of every transition | actor type |
| `refunds` | monthly by id | Refunds | status, amount > 0 |
| `payouts` | none | Payouts (low volume) | status, amount > 0 |
| `merchant_config` | none | Projection of `merchants.merchant.state.v1` | — |
| `processed_events` | none | Consumer dedup | PK (event_id, consumer) |
| `outbox` | daily by id, dropped after 3 d | Transactional outbox | insert-only for the app |

Partial indexes serve the operational queues: `AUTHORIZING` (recovery), `REQUIRES_REVIEW` (review queue), `AUTHORIZED` (7-day expiry).

## ledger-service (`ledger` database)

| Table | Partitioning | Purpose |
| --- | --- | --- |
| `ledger_accounts` | none | One per (merchant or platform, type, currency); `UNIQUE NULLS NOT DISTINCT` |
| `journal_entries` | monthly by id (= source time) | Append-only; `CHECK (id = uuidv7_derived(source_id, posting_type))` |
| `journal_lines` | monthly by entry_id | Debit/credit lines; `posted_at` is the balance watermark |
| `balance_snapshots` | none | Balance as of a cutoff ≥ 5 min in the past |
| `account_balances` | none | Display projection (eventually consistent) |
| `payout_reservations` | none | Reservation state per payout |
| `ledger_day_digests` | none | Daily hash chain (tamper evidence) |
| `outbox` | daily | JournalEntryPosted, LedgerPostingRejected |

**Enforced by the database:**
- every entry has ≥ 2 lines and debits = credits per currency (deferred constraint trigger, checked at commit);
- line currency and merchant match the account;
- no `UPDATE`, `DELETE` or `TRUNCATE` on journal tables (no grant, plus a trigger).

## merchant-service (`merchants` database)

| Table | Purpose | Notes |
| --- | --- | --- |
| `merchants` | Merchant profile, fraud policy, limits | review score < decline score |
| `merchant_members` | Dashboard user ↔ merchant ↔ role | identities live in Keycloak |
| `api_keys` | HMAC keys | id format `pk_<mode>_<24 alnum>`; secret envelope-encrypted; scopes ⊆ allowed set |
| `webhook_endpoints` | Endpoints + signing secrets | https only; rotation overlap via previous secret |
| `bank_accounts` | Payout destinations | account number and holder encrypted |
| `outbox` | MerchantState, WebhookEndpointState, audit | NULL payload = tombstone |

## notification-service (`notifications` database)

| Table | Partitioning | Purpose |
| --- | --- | --- |
| `endpoint_projection` | none | Projection of webhook endpoints |
| `webhook_events` | daily by event_id | Rendered webhook body (PK = source event id) |
| `webhook_deliveries` | daily by id | Durable retry schedule; id derived from (event, endpoint); lease required when IN_FLIGHT |
| `webhook_attempts` | daily by delivery_id | Attempt log shown to merchants |
| `endpoint_health` | none | Consecutive failures, circuit, auto-disable |

## ClickHouse (`payguard` database)

| Table | Engine | ORDER BY | Retention |
| --- | --- | --- | --- |
| `payment_events` | MergeTree | (merchant_id, occurred_at, payment_id) | 13 months |
| `payments_latest` | ReplacingMergeTree(aggregate_version), fed by MV | (merchant_id, created_at, payment_id) | 13 months |
| `fraud_decisions` | MergeTree | (merchant_id, decided_at, payment_id) | 13 months |
| `webhook_deliveries` | MergeTree | (merchant_id, attempted_at) | 90 days |
| `ledger_lines` | ReplacingMergeTree | (merchant_id, posted_at, entry_id, line_no) | 13 months |
| `merchant_minute_stats` | AggregatingMergeTree (MV) | (merchant_id, minute, currency) | 13 months |
| `merchant_hour_stats` | AggregatingMergeTree (MV) | (merchant_id, hour, currency, ip_country, card_brand, device_type) | 5 years |
| `platform_minute_stats` | AggregatingMergeTree (MV) | (minute, currency) | 5 years |
| `platform_hour_stats` | AggregatingMergeTree (MV) | (hour, currency, ip_country, card_brand, device_type) | 5 years |

**Access control:**
- `payguard_merchant_reader`: merchant tables only, row policy on `SQL_payguard_merchant_id`, refused without the setting.
- `payguard_ops_reader`: everything.
- `payguard_ingest`: insert.

**Counting rule:** attempts and approvals come only from outcome events (one per payment); volume comes from `PaymentCaptured` and `RefundSucceeded`.
