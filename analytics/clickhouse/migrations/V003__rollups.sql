-- Pre-aggregated rollups (ADR-0011). Fed by materialized views on payment_events at insert time.
-- Measures are SimpleAggregateFunction(sum, ...): rows merge by summing; queries must still
-- GROUP BY and sum() because unmerged parts can hold several rows per key.
--
-- Counting rules (docs/04-payment-state-machine.md): every payment emits exactly ONE outcome
-- event (Authorized / RequiresReview / Declined / Failed), so attempts and approvals are
-- counted from outcome events only. Volume comes from PaymentCaptured / RefundSucceeded.
--
-- Retry safety: the ingestor retries a batch with the same insert_deduplication_token and
-- deduplicate_blocks_in_dependent_materialized_views = 1. For MV output to be deduplicated
-- too, EVERY target table needs a deduplication window. Without it a retried batch is
-- skipped in payment_events but counted twice here (caught by tools/verify-clickhouse.sh).
-- SharedMergeTree on ClickHouse Cloud has a replicated window by default; the explicit
-- setting covers local and self-managed deployments.

-- 1) Merchant time series, minute resolution (live charts, ranges up to ~7 days).
CREATE TABLE IF NOT EXISTS payguard.merchant_minute_stats
(
    merchant_id      UUID,
    minute           DateTime('UTC'),
    currency         LowCardinality(String),
    attempts         SimpleAggregateFunction(sum, UInt64),
    approved         SimpleAggregateFunction(sum, UInt64),
    review           SimpleAggregateFunction(sum, UInt64),
    declined         SimpleAggregateFunction(sum, UInt64),
    fraud_declined   SimpleAggregateFunction(sum, UInt64),
    failed           SimpleAggregateFunction(sum, UInt64),
    unscored         SimpleAggregateFunction(sum, UInt64),
    fraud_score_sum  SimpleAggregateFunction(sum, UInt64),
    captured_count   SimpleAggregateFunction(sum, UInt64),
    captured_minor   SimpleAggregateFunction(sum, Int64),
    refunded_count   SimpleAggregateFunction(sum, UInt64),
    refunded_minor   SimpleAggregateFunction(sum, Int64)
)
ENGINE = AggregatingMergeTree
PARTITION BY toYYYYMM(minute)
ORDER BY (merchant_id, minute, currency)
TTL minute + INTERVAL 13 MONTH DELETE
SETTINGS non_replicated_deduplication_window = 10000;   -- required for MV-retry dedup (see header)

-- 2) Merchant breakdowns + long-range series, hour resolution with dimensions.
CREATE TABLE IF NOT EXISTS payguard.merchant_hour_stats
(
    merchant_id      UUID,
    hour             DateTime('UTC'),
    currency         LowCardinality(String),
    ip_country       LowCardinality(String),
    card_brand       LowCardinality(String),
    device_type      LowCardinality(String),
    attempts         SimpleAggregateFunction(sum, UInt64),
    approved         SimpleAggregateFunction(sum, UInt64),
    review           SimpleAggregateFunction(sum, UInt64),
    declined         SimpleAggregateFunction(sum, UInt64),
    fraud_declined   SimpleAggregateFunction(sum, UInt64),
    failed           SimpleAggregateFunction(sum, UInt64),
    unscored         SimpleAggregateFunction(sum, UInt64),
    fraud_score_sum  SimpleAggregateFunction(sum, UInt64),
    captured_count   SimpleAggregateFunction(sum, UInt64),
    captured_minor   SimpleAggregateFunction(sum, Int64),
    refunded_count   SimpleAggregateFunction(sum, UInt64),
    refunded_minor   SimpleAggregateFunction(sum, Int64)
)
ENGINE = AggregatingMergeTree
PARTITION BY toYYYYMM(hour)
ORDER BY (merchant_id, hour, currency, ip_country, card_brand, device_type)
TTL hour + INTERVAL 5 YEAR DELETE
SETTINGS non_replicated_deduplication_window = 10000;   -- required for MV-retry dedup (see header)

-- 3) Platform-wide (ops) views: no merchant dimension.
CREATE TABLE IF NOT EXISTS payguard.platform_minute_stats
(
    minute           DateTime('UTC'),
    currency         LowCardinality(String),
    attempts         SimpleAggregateFunction(sum, UInt64),
    approved         SimpleAggregateFunction(sum, UInt64),
    review           SimpleAggregateFunction(sum, UInt64),
    declined         SimpleAggregateFunction(sum, UInt64),
    fraud_declined   SimpleAggregateFunction(sum, UInt64),
    failed           SimpleAggregateFunction(sum, UInt64),
    unscored         SimpleAggregateFunction(sum, UInt64),
    fraud_score_sum  SimpleAggregateFunction(sum, UInt64),
    captured_count   SimpleAggregateFunction(sum, UInt64),
    captured_minor   SimpleAggregateFunction(sum, Int64),
    refunded_count   SimpleAggregateFunction(sum, UInt64),
    refunded_minor   SimpleAggregateFunction(sum, Int64)
)
ENGINE = AggregatingMergeTree
PARTITION BY toYYYYMM(minute)
ORDER BY (minute, currency)
TTL minute + INTERVAL 5 YEAR DELETE
SETTINGS non_replicated_deduplication_window = 10000;   -- required for MV-retry dedup (see header)

CREATE TABLE IF NOT EXISTS payguard.platform_hour_stats
(
    hour             DateTime('UTC'),
    currency         LowCardinality(String),
    ip_country       LowCardinality(String),
    card_brand       LowCardinality(String),
    device_type      LowCardinality(String),
    attempts         SimpleAggregateFunction(sum, UInt64),
    approved         SimpleAggregateFunction(sum, UInt64),
    review           SimpleAggregateFunction(sum, UInt64),
    declined         SimpleAggregateFunction(sum, UInt64),
    fraud_declined   SimpleAggregateFunction(sum, UInt64),
    failed           SimpleAggregateFunction(sum, UInt64),
    unscored         SimpleAggregateFunction(sum, UInt64),
    fraud_score_sum  SimpleAggregateFunction(sum, UInt64),
    captured_count   SimpleAggregateFunction(sum, UInt64),
    captured_minor   SimpleAggregateFunction(sum, Int64),
    refunded_count   SimpleAggregateFunction(sum, UInt64),
    refunded_minor   SimpleAggregateFunction(sum, Int64)
)
ENGINE = AggregatingMergeTree
PARTITION BY toYYYYMM(hour)
ORDER BY (hour, currency, ip_country, card_brand, device_type)
TTL hour + INTERVAL 5 YEAR DELETE
SETTINGS non_replicated_deduplication_window = 10000;   -- required for MV-retry dedup (see header)

-- Materialized views. One per target, all reading payment_events (no cascades: simpler
-- to reason about and to backfill). Shared measure expressions are repeated on purpose.
CREATE MATERIALIZED VIEW IF NOT EXISTS payguard.merchant_minute_stats_mv TO payguard.merchant_minute_stats AS
SELECT
    merchant_id,
    toStartOfMinute(occurred_at) AS minute,
    currency,
    countIf(event_type IN ('PaymentAuthorized', 'PaymentRequiresReview', 'PaymentDeclined', 'PaymentFailed')) AS attempts,
    countIf(event_type = 'PaymentAuthorized')                                    AS approved,
    countIf(event_type = 'PaymentRequiresReview')                                AS review,
    countIf(event_type = 'PaymentDeclined')                                      AS declined,
    countIf(event_type = 'PaymentDeclined' AND decline_source = 'FRAUD')         AS fraud_declined,
    countIf(event_type = 'PaymentFailed')                                        AS failed,
    countIf(event_type IN ('PaymentAuthorized', 'PaymentRequiresReview', 'PaymentDeclined', 'PaymentFailed') AND fraud_unscored) AS unscored,
    sumIf(toUInt64(fraud_score), event_type IN ('PaymentAuthorized', 'PaymentRequiresReview', 'PaymentDeclined', 'PaymentFailed')) AS fraud_score_sum,
    countIf(event_type = 'PaymentCaptured')                                      AS captured_count,
    sumIf(event_amount_minor, event_type = 'PaymentCaptured')                    AS captured_minor,
    countIf(event_type = 'RefundSucceeded')                                      AS refunded_count,
    sumIf(event_amount_minor, event_type = 'RefundSucceeded')                    AS refunded_minor
FROM payguard.payment_events
GROUP BY merchant_id, minute, currency;

CREATE MATERIALIZED VIEW IF NOT EXISTS payguard.merchant_hour_stats_mv TO payguard.merchant_hour_stats AS
SELECT
    merchant_id,
    toStartOfHour(occurred_at) AS hour,
    currency, ip_country, card_brand, device_type,
    countIf(event_type IN ('PaymentAuthorized', 'PaymentRequiresReview', 'PaymentDeclined', 'PaymentFailed')) AS attempts,
    countIf(event_type = 'PaymentAuthorized')                                    AS approved,
    countIf(event_type = 'PaymentRequiresReview')                                AS review,
    countIf(event_type = 'PaymentDeclined')                                      AS declined,
    countIf(event_type = 'PaymentDeclined' AND decline_source = 'FRAUD')         AS fraud_declined,
    countIf(event_type = 'PaymentFailed')                                        AS failed,
    countIf(event_type IN ('PaymentAuthorized', 'PaymentRequiresReview', 'PaymentDeclined', 'PaymentFailed') AND fraud_unscored) AS unscored,
    sumIf(toUInt64(fraud_score), event_type IN ('PaymentAuthorized', 'PaymentRequiresReview', 'PaymentDeclined', 'PaymentFailed')) AS fraud_score_sum,
    countIf(event_type = 'PaymentCaptured')                                      AS captured_count,
    sumIf(event_amount_minor, event_type = 'PaymentCaptured')                    AS captured_minor,
    countIf(event_type = 'RefundSucceeded')                                      AS refunded_count,
    sumIf(event_amount_minor, event_type = 'RefundSucceeded')                    AS refunded_minor
FROM payguard.payment_events
GROUP BY merchant_id, hour, currency, ip_country, card_brand, device_type;

CREATE MATERIALIZED VIEW IF NOT EXISTS payguard.platform_minute_stats_mv TO payguard.platform_minute_stats AS
SELECT
    toStartOfMinute(occurred_at) AS minute,
    currency,
    countIf(event_type IN ('PaymentAuthorized', 'PaymentRequiresReview', 'PaymentDeclined', 'PaymentFailed')) AS attempts,
    countIf(event_type = 'PaymentAuthorized')                                    AS approved,
    countIf(event_type = 'PaymentRequiresReview')                                AS review,
    countIf(event_type = 'PaymentDeclined')                                      AS declined,
    countIf(event_type = 'PaymentDeclined' AND decline_source = 'FRAUD')         AS fraud_declined,
    countIf(event_type = 'PaymentFailed')                                        AS failed,
    countIf(event_type IN ('PaymentAuthorized', 'PaymentRequiresReview', 'PaymentDeclined', 'PaymentFailed') AND fraud_unscored) AS unscored,
    sumIf(toUInt64(fraud_score), event_type IN ('PaymentAuthorized', 'PaymentRequiresReview', 'PaymentDeclined', 'PaymentFailed')) AS fraud_score_sum,
    countIf(event_type = 'PaymentCaptured')                                      AS captured_count,
    sumIf(event_amount_minor, event_type = 'PaymentCaptured')                    AS captured_minor,
    countIf(event_type = 'RefundSucceeded')                                      AS refunded_count,
    sumIf(event_amount_minor, event_type = 'RefundSucceeded')                    AS refunded_minor
FROM payguard.payment_events
GROUP BY minute, currency;

CREATE MATERIALIZED VIEW IF NOT EXISTS payguard.platform_hour_stats_mv TO payguard.platform_hour_stats AS
SELECT
    toStartOfHour(occurred_at) AS hour,
    currency, ip_country, card_brand, device_type,
    countIf(event_type IN ('PaymentAuthorized', 'PaymentRequiresReview', 'PaymentDeclined', 'PaymentFailed')) AS attempts,
    countIf(event_type = 'PaymentAuthorized')                                    AS approved,
    countIf(event_type = 'PaymentRequiresReview')                                AS review,
    countIf(event_type = 'PaymentDeclined')                                      AS declined,
    countIf(event_type = 'PaymentDeclined' AND decline_source = 'FRAUD')         AS fraud_declined,
    countIf(event_type = 'PaymentFailed')                                        AS failed,
    countIf(event_type IN ('PaymentAuthorized', 'PaymentRequiresReview', 'PaymentDeclined', 'PaymentFailed') AND fraud_unscored) AS unscored,
    sumIf(toUInt64(fraud_score), event_type IN ('PaymentAuthorized', 'PaymentRequiresReview', 'PaymentDeclined', 'PaymentFailed')) AS fraud_score_sum,
    countIf(event_type = 'PaymentCaptured')                                      AS captured_count,
    sumIf(event_amount_minor, event_type = 'PaymentCaptured')                    AS captured_minor,
    countIf(event_type = 'RefundSucceeded')                                      AS refunded_count,
    sumIf(event_amount_minor, event_type = 'RefundSucceeded')                    AS refunded_minor
FROM payguard.payment_events
GROUP BY hour, currency, ip_country, card_brand, device_type;
