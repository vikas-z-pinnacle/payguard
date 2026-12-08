-- Fact tables fed by analytics-ingestor (ADR-0011). No raw PII: hashes and coarse
-- attributes only (ADR-0021). Empty string = "unknown" (avoids Nullable overhead).

-- Every payment lifecycle event (one row per Kafka event on payments.payment.events.v1).
CREATE TABLE IF NOT EXISTS payguard.payment_events
(
    event_id               UUID,
    event_type             LowCardinality(String),
    occurred_at            DateTime64(3, 'UTC') CODEC(Delta, ZSTD(3)),
    ingested_at            DateTime64(3, 'UTC') DEFAULT now64(3) CODEC(Delta, ZSTD(3)),
    merchant_id            UUID,
    payment_id             UUID,
    aggregate_version      UInt32,
    status                 LowCardinality(String),
    capture_method         LowCardinality(String),
    currency               LowCardinality(String),
    amount_minor           Int64 CODEC(T64, ZSTD(1)),
    amount_captured_minor  Int64 CODEC(T64, ZSTD(1)),
    amount_refunded_minor  Int64 CODEC(T64, ZSTD(1)),
    -- The amount this event moved: captured / refunded / reversed amount, else 0.
    event_amount_minor     Int64 CODEC(T64, ZSTD(1)),
    card_brand             LowCardinality(String),
    card_country           LowCardinality(String),
    card_funding           LowCardinality(String),
    card_bin               String CODEC(ZSTD(3)),
    card_fingerprint       String CODEC(ZSTD(3)),
    customer_email_hash    String CODEC(ZSTD(3)),
    ip_country             LowCardinality(String),
    device_type            LowCardinality(String),
    billing_country        LowCardinality(String),
    fraud_decision         LowCardinality(String),
    fraud_score            UInt8,
    fraud_reasons          Array(LowCardinality(String)),
    fraud_degraded         Bool,
    fraud_unscored         Bool,
    decline_source         LowCardinality(String),
    decline_code           LowCardinality(String),
    created_at             DateTime64(3, 'UTC') CODEC(Delta, ZSTD(3))
)
ENGINE = MergeTree
PARTITION BY toYYYYMM(occurred_at)
ORDER BY (merchant_id, occurred_at, payment_id)
TTL toDateTime(occurred_at) + INTERVAL 13 MONTH DELETE
SETTINGS index_granularity = 8192,
         -- Retried inserts with the same insert_deduplication_token are skipped (self-managed/local;
         -- SharedMergeTree on ClickHouse Cloud deduplicates by default).
         non_replicated_deduplication_window = 10000;

-- Current state per payment, for "transactions" lists. Collapses to the highest
-- aggregate_version per (merchant_id, created_at, payment_id) during merges; queries use FINAL.
CREATE TABLE IF NOT EXISTS payguard.payments_latest
(
    merchant_id            UUID,
    created_at             DateTime64(3, 'UTC') CODEC(Delta, ZSTD(3)),
    payment_id             UUID,
    aggregate_version      UInt32,
    updated_at             DateTime64(3, 'UTC'),
    status                 LowCardinality(String),
    capture_method         LowCardinality(String),
    currency               LowCardinality(String),
    amount_minor           Int64,
    amount_captured_minor  Int64,
    amount_refunded_minor  Int64,
    card_brand             LowCardinality(String),
    card_last4_hint        String,           -- not populated from events in v1 (kept for UI parity)
    ip_country             LowCardinality(String),
    device_type            LowCardinality(String),
    fraud_decision         LowCardinality(String),
    fraud_score            UInt8,
    decline_code           LowCardinality(String)
)
ENGINE = ReplacingMergeTree(aggregate_version)
PARTITION BY toYYYYMM(created_at)
ORDER BY (merchant_id, created_at, payment_id)
TTL toDateTime(created_at) + INTERVAL 13 MONTH DELETE
SETTINGS non_replicated_deduplication_window = 10000;

CREATE MATERIALIZED VIEW IF NOT EXISTS payguard.payments_latest_mv TO payguard.payments_latest AS
SELECT
    merchant_id, created_at, payment_id, aggregate_version,
    occurred_at AS updated_at,
    status, capture_method, currency,
    amount_minor, amount_captured_minor, amount_refunded_minor,
    card_brand, '' AS card_last4_hint, ip_country, device_type,
    fraud_decision, fraud_score, decline_code
FROM payguard.payment_events;

CREATE TABLE IF NOT EXISTS payguard.fraud_decisions
(
    decided_at        DateTime64(3, 'UTC') CODEC(Delta, ZSTD(3)),
    merchant_id       UUID,
    payment_id        UUID,
    event_id          UUID,
    decision          LowCardinality(String),
    score             UInt8,
    reasons           Array(LowCardinality(String)),
    degraded          Bool,
    model_version     LowCardinality(String),
    latency_micros    UInt32 CODEC(T64, ZSTD(1)),
    amount_minor      Int64 CODEC(T64, ZSTD(1)),
    currency          LowCardinality(String),
    card_fingerprint  String CODEC(ZSTD(3))
)
ENGINE = MergeTree
PARTITION BY toYYYYMM(decided_at)
ORDER BY (merchant_id, decided_at, payment_id)
TTL toDateTime(decided_at) + INTERVAL 13 MONTH DELETE
SETTINGS non_replicated_deduplication_window = 10000;

CREATE TABLE IF NOT EXISTS payguard.webhook_deliveries
(
    attempted_at   DateTime64(3, 'UTC') CODEC(Delta, ZSTD(3)),
    merchant_id    UUID,
    delivery_id    UUID,
    event_id       UUID,
    endpoint_id    UUID,
    event_type     LowCardinality(String),
    attempt        UInt16,
    outcome        LowCardinality(String),
    http_status    UInt16,                   -- 0 = no HTTP response (timeout, connection error)
    latency_ms     UInt32,
    error_code     LowCardinality(String)
)
ENGINE = MergeTree
PARTITION BY toYYYYMM(attempted_at)
ORDER BY (merchant_id, attempted_at)
TTL toDateTime(attempted_at) + INTERVAL 90 DAY DELETE
SETTINGS non_replicated_deduplication_window = 10000;

-- Ledger lines (from JournalEntryPosted), for fee revenue and balance history charts.
CREATE TABLE IF NOT EXISTS payguard.ledger_lines
(
    posted_at            DateTime64(3, 'UTC') CODEC(Delta, ZSTD(3)),
    merchant_id          UUID,
    entry_id             UUID,
    line_no              UInt16,
    source_type          LowCardinality(String),
    source_id            UUID,
    posting_type         LowCardinality(String),
    account_type         LowCardinality(String),
    direction            LowCardinality(String),   -- DEBIT / CREDIT
    amount_minor         Int64 CODEC(T64, ZSTD(1)),
    currency             LowCardinality(String)
)
ENGINE = ReplacingMergeTree
PARTITION BY toYYYYMM(posted_at)
ORDER BY (merchant_id, posted_at, entry_id, line_no)
TTL toDateTime(posted_at) + INTERVAL 13 MONTH DELETE
SETTINGS non_replicated_deduplication_window = 10000;
