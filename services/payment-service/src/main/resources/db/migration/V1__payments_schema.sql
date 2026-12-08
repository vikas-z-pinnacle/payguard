-- =============================================================================
-- payment-service: payments, refunds, payouts, idempotency, outbox.
-- Roles (created by the platform bootstrap, not Flyway):
--   payment_owner  runs migrations, owns tables (RLS does not apply to the owner)
--   payment_app    the service at runtime (RLS applies)
--   debezium       logical replication of the outbox
-- State machine: docs/04-payment-state-machine.md
-- =============================================================================

-- -----------------------------------------------------------------------------
-- payments: range-partitioned by UUIDv7 id, one partition per month (ADR-0022).
-- Holds no PAN/CVV (ADR-0013); PII only encrypted + keyed-hashed (ADR-0021).
-- -----------------------------------------------------------------------------
CREATE TABLE payments (
    id                      uuid        NOT NULL,
    merchant_id             uuid        NOT NULL,
    idempotency_key         text        NOT NULL,
    status                  text        NOT NULL,
    capture_method          text        NOT NULL,
    amount_minor            bigint      NOT NULL,
    amount_captured_minor   bigint      NOT NULL DEFAULT 0,
    amount_refunded_minor   bigint      NOT NULL DEFAULT 0,
    currency                char(3)     NOT NULL,
    description             text,
    statement_descriptor    text,
    metadata                jsonb       NOT NULL DEFAULT '{}'::jsonb,

    -- Payment method: vault token + non-sensitive card attributes only.
    pm_token                text        NOT NULL,
    card_fingerprint        text        NOT NULL,
    card_brand              text        NOT NULL,
    card_bin                text        NOT NULL,
    card_last4              char(4)     NOT NULL,
    card_exp_month          smallint    NOT NULL,
    card_exp_year           smallint    NOT NULL,
    card_country            char(2),
    card_funding            text,

    -- Customer data: encrypted with the customer's data key (crypto-shredding) + keyed hashes for lookup.
    customer_key_id         uuid,
    customer_email_enc      bytea,
    customer_email_hash     bytea,
    customer_phone_enc      bytea,
    customer_phone_hash     bytea,
    customer_name_enc       bytea,
    billing_country         char(2),
    ip_hash                 bytea,
    ip_country              char(2),
    device_id_hash          bytea,
    device_type             text,

    -- Fraud outcome (this row is the system of record for the decision).
    fraud_decision          text,
    fraud_score             smallint,
    fraud_reasons           jsonb       NOT NULL DEFAULT '[]'::jsonb,
    fraud_degraded          boolean     NOT NULL DEFAULT false,
    fraud_unscored          boolean     NOT NULL DEFAULT false,
    fraud_model_version     text,

    -- Outcome details.
    acquirer_reference      text,
    decline_code            text,
    failure_code            text,
    cancel_reason           text,
    review_decided_by       text,
    review_decided_at       timestamptz,

    version                 integer     NOT NULL DEFAULT 0,
    created_at              timestamptz NOT NULL,
    updated_at              timestamptz NOT NULL,
    authorized_at           timestamptz,
    captured_at             timestamptz,
    canceled_at             timestamptz,

    CONSTRAINT payments_pk PRIMARY KEY (id),
    CONSTRAINT payments_status_chk CHECK (status IN (
        'AUTHORIZING', 'REQUIRES_REVIEW', 'AUTHORIZED', 'CAPTURED', 'PARTIALLY_REFUNDED',
        'REFUNDED', 'DECLINED', 'FAILED', 'CANCELED', 'REVERSED')),
    CONSTRAINT payments_capture_method_chk CHECK (capture_method IN ('automatic', 'manual')),
    CONSTRAINT payments_amount_chk CHECK (amount_minor > 0 AND amount_minor <= 99999999999),
    CONSTRAINT payments_amounts_order_chk CHECK (
        amount_refunded_minor >= 0
        AND amount_refunded_minor <= amount_captured_minor
        AND amount_captured_minor <= amount_minor),
    CONSTRAINT payments_captured_state_chk CHECK (
        (amount_captured_minor > 0)
        = (status IN ('CAPTURED', 'PARTIALLY_REFUNDED', 'REFUNDED', 'REVERSED'))),
    CONSTRAINT payments_currency_chk CHECK (currency ~ '^[A-Z]{3}$'),
    CONSTRAINT payments_card_chk CHECK (
        card_last4 ~ '^[0-9]{4}$'
        AND card_bin ~ '^[0-9]{6,8}$'
        AND card_exp_month BETWEEN 1 AND 12
        AND card_exp_year BETWEEN 2000 AND 2100),
    CONSTRAINT payments_fraud_chk CHECK (
        (fraud_decision IS NULL OR fraud_decision IN ('APPROVE', 'REVIEW', 'DECLINE'))
        AND (fraud_score IS NULL OR fraud_score BETWEEN 0 AND 100)),
    CONSTRAINT payments_metadata_chk CHECK (jsonb_typeof(metadata) = 'object'),
    CONSTRAINT payments_descriptor_chk CHECK (statement_descriptor IS NULL OR char_length(statement_descriptor) <= 22)
) PARTITION BY RANGE (id);

COMMENT ON TABLE payments IS 'Payment aggregate. Partitioned monthly by UUIDv7 id; hot retention 180 days, then archived.';

-- Merchant list views: newest first, cursor = id (UUIDv7 is time-ordered).
CREATE INDEX payments_merchant_id_idx ON payments (merchant_id, id DESC);
CREATE INDEX payments_merchant_status_idx ON payments (merchant_id, status, id DESC);
-- Operational queues (small partial indexes).
CREATE INDEX payments_authorizing_idx ON payments (id) WHERE status = 'AUTHORIZING';       -- recovery job
CREATE INDEX payments_review_idx ON payments (id) WHERE status = 'REQUIRES_REVIEW';        -- review queue
CREATE INDEX payments_authorized_idx ON payments (id) WHERE status = 'AUTHORIZED';         -- 7-day expiry job
-- Reconciliation with acquirer reports; GDPR access/erasure by customer.
CREATE INDEX payments_acquirer_ref_idx ON payments (acquirer_reference) WHERE acquirer_reference IS NOT NULL;
CREATE INDEX payments_customer_email_idx ON payments (customer_email_hash) WHERE customer_email_hash IS NOT NULL;

-- -----------------------------------------------------------------------------
-- Idempotency keys: the DATABASE guarantee behind Redis (ADR-0009, ADR-0022).
-- Not partitioned, so the primary key enforces uniqueness across all time in it.
-- Rows are purged after 7 days in small batches (purge_idempotency_keys).
-- Inserted in the same transaction as the write-ahead payment/refund/payout row.
-- -----------------------------------------------------------------------------
CREATE TABLE idempotency_keys (
    merchant_id          uuid        NOT NULL,
    idempotency_key      text        NOT NULL,
    request_fingerprint  bytea       NOT NULL,
    resource_type        text        NOT NULL,
    resource_id          uuid        NOT NULL,
    created_at           timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT idempotency_keys_pk PRIMARY KEY (merchant_id, idempotency_key),
    CONSTRAINT idempotency_keys_key_chk CHECK (char_length(idempotency_key) BETWEEN 1 AND 255),
    CONSTRAINT idempotency_keys_fp_chk CHECK (octet_length(request_fingerprint) = 32),
    CONSTRAINT idempotency_keys_type_chk CHECK (resource_type IN ('payment', 'capture', 'cancel', 'refund', 'payout'))
) WITH (fillfactor = 90, autovacuum_vacuum_scale_factor = 0.01, autovacuum_vacuum_cost_delay = 0);

CREATE INDEX idempotency_keys_created_at_idx ON idempotency_keys (created_at);

-- Runs as the owner (SECURITY DEFINER) so the cross-tenant purge isn't filtered by RLS.
-- Called repeatedly by a scheduled job until it returns 0.
CREATE FUNCTION purge_idempotency_keys(retention interval DEFAULT interval '7 days', batch_size int DEFAULT 5000)
RETURNS int LANGUAGE sql SECURITY DEFINER SET search_path = public, pg_temp AS $$
    WITH doomed AS (
        SELECT merchant_id, idempotency_key FROM idempotency_keys
        WHERE created_at < now() - retention
        ORDER BY created_at
        LIMIT batch_size
        FOR UPDATE SKIP LOCKED
    ), deleted AS (
        DELETE FROM idempotency_keys k USING doomed d
        WHERE k.merchant_id = d.merchant_id AND k.idempotency_key = d.idempotency_key
        RETURNING 1
    )
    SELECT count(*)::int FROM deleted
$$;
REVOKE ALL ON FUNCTION purge_idempotency_keys(interval, int) FROM PUBLIC;

-- -----------------------------------------------------------------------------
-- Status history (audit trail of every transition).
-- -----------------------------------------------------------------------------
CREATE TABLE payment_status_history (
    id           uuid        NOT NULL,
    payment_id   uuid        NOT NULL,
    merchant_id  uuid        NOT NULL,
    from_status  text,
    to_status    text        NOT NULL,
    reason       text,
    actor_type   text        NOT NULL,
    actor_id     text        NOT NULL,
    created_at   timestamptz NOT NULL,
    CONSTRAINT payment_status_history_pk PRIMARY KEY (id),
    CONSTRAINT payment_status_history_actor_chk CHECK (actor_type IN ('api_key', 'user', 'system'))
) PARTITION BY RANGE (id);

CREATE INDEX payment_status_history_payment_idx ON payment_status_history (payment_id, id);

-- -----------------------------------------------------------------------------
-- Refunds (partitioned like payments).
-- -----------------------------------------------------------------------------
CREATE TABLE refunds (
    id                  uuid        NOT NULL,
    payment_id          uuid        NOT NULL,
    merchant_id         uuid        NOT NULL,
    idempotency_key     text        NOT NULL,
    amount_minor        bigint      NOT NULL,
    currency            char(3)     NOT NULL,
    status              text        NOT NULL,
    reason              text,
    failure_code        text,
    acquirer_reference  text,
    version             integer     NOT NULL DEFAULT 0,
    created_at          timestamptz NOT NULL,
    updated_at          timestamptz NOT NULL,
    CONSTRAINT refunds_pk PRIMARY KEY (id),
    CONSTRAINT refunds_status_chk CHECK (status IN ('PENDING', 'SUCCEEDED', 'FAILED')),
    CONSTRAINT refunds_amount_chk CHECK (amount_minor > 0),
    CONSTRAINT refunds_reason_chk CHECK (reason IS NULL OR reason IN ('requested_by_customer', 'duplicate', 'fraudulent', 'other'))
) PARTITION BY RANGE (id);

CREATE INDEX refunds_merchant_idx ON refunds (merchant_id, id DESC);
CREATE INDEX refunds_payment_idx ON refunds (payment_id);
CREATE INDEX refunds_pending_idx ON refunds (id) WHERE status = 'PENDING';

-- -----------------------------------------------------------------------------
-- Payouts (low volume: not partitioned).
-- -----------------------------------------------------------------------------
CREATE TABLE payouts (
    id                    uuid        NOT NULL,
    merchant_id           uuid        NOT NULL,
    idempotency_key       text        NOT NULL,
    amount_minor          bigint      NOT NULL,
    currency              char(3)     NOT NULL,
    bank_account_id       uuid        NOT NULL,
    bank_account_last4    char(4)     NOT NULL,
    status                text        NOT NULL,
    description           text,
    failure_code          text,
    version               integer     NOT NULL DEFAULT 0,
    created_at            timestamptz NOT NULL,
    updated_at            timestamptz NOT NULL,
    in_transit_at         timestamptz,
    paid_at               timestamptz,
    CONSTRAINT payouts_pk PRIMARY KEY (id),
    CONSTRAINT payouts_status_chk CHECK (status IN ('PENDING', 'IN_TRANSIT', 'PAID', 'FAILED', 'CANCELED')),
    CONSTRAINT payouts_amount_chk CHECK (amount_minor > 0)
);

CREATE INDEX payouts_merchant_idx ON payouts (merchant_id, id DESC);
CREATE INDEX payouts_open_idx ON payouts (status, id) WHERE status IN ('PENDING', 'IN_TRANSIT');

-- -----------------------------------------------------------------------------
-- Local projection of merchant configuration (from merchants.merchant.state.v1).
-- -----------------------------------------------------------------------------
CREATE TABLE merchant_config (
    merchant_id               uuid        NOT NULL,
    status                    text        NOT NULL,
    default_currency          char(3)     NOT NULL,
    fraud_fallback_mode       text        NOT NULL,
    fraud_fallback_threshold  bigint      NOT NULL,
    fraud_review_score        smallint    NOT NULL,
    fraud_decline_score       smallint    NOT NULL,
    payouts_enabled           boolean     NOT NULL,
    version                   bigint      NOT NULL,
    updated_at                timestamptz NOT NULL,
    CONSTRAINT merchant_config_pk PRIMARY KEY (merchant_id)
);

-- Consumer deduplication for events this service consumes (ledger rejections, merchant state).
CREATE TABLE processed_events (
    event_id      uuid        NOT NULL,
    consumer      text        NOT NULL,
    processed_at  timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT processed_events_pk PRIMARY KEY (event_id, consumer)
);

-- -----------------------------------------------------------------------------
-- Transactional outbox (ADR-0005). Daily partitions, dropped after 3 days;
-- Debezium reads inserts from the WAL, rows are never updated or deleted.
-- -----------------------------------------------------------------------------
CREATE TABLE outbox (
    id              uuid        NOT NULL,
    aggregate_type  text        NOT NULL,
    aggregate_id    uuid        NOT NULL,
    event_type      text        NOT NULL,
    payload         bytea       NOT NULL,
    headers         jsonb       NOT NULL DEFAULT '{}'::jsonb,
    created_at      timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT outbox_pk PRIMARY KEY (id)
) PARTITION BY RANGE (id);

COMMENT ON COLUMN outbox.aggregate_type IS 'Routes to a topic: payment -> payments.payment.events.v1, payout -> payments.payout.events.v1.';
COMMENT ON COLUMN outbox.payload IS 'Avro binary (Confluent wire format: magic byte + schema id + body), written by the service.';

-- Initial partitions; a scheduled job keeps 12 months / 14 days ahead.
SELECT create_monthly_uuidv7_partitions('payments', (date_trunc('month', now()) - interval '1 month')::date, 14);
SELECT create_monthly_uuidv7_partitions('payment_status_history', (date_trunc('month', now()) - interval '1 month')::date, 14);
SELECT create_monthly_uuidv7_partitions('refunds', (date_trunc('month', now()) - interval '1 month')::date, 14);
SELECT create_daily_uuidv7_partitions('outbox', (now() - interval '1 day')::date, 16);

-- -----------------------------------------------------------------------------
-- Row-level security (ADR-0013). payment_app is not the owner, so policies apply.
-- -----------------------------------------------------------------------------
ALTER TABLE payments               ENABLE ROW LEVEL SECURITY;
ALTER TABLE refunds                ENABLE ROW LEVEL SECURITY;
ALTER TABLE payouts                ENABLE ROW LEVEL SECURITY;
ALTER TABLE payment_status_history ENABLE ROW LEVEL SECURITY;
ALTER TABLE idempotency_keys       ENABLE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON payments
    USING (merchant_id = app_current_merchant() OR app_cross_tenant())
    WITH CHECK (merchant_id = app_current_merchant() OR app_cross_tenant());
CREATE POLICY tenant_isolation ON refunds
    USING (merchant_id = app_current_merchant() OR app_cross_tenant())
    WITH CHECK (merchant_id = app_current_merchant() OR app_cross_tenant());
CREATE POLICY tenant_isolation ON payouts
    USING (merchant_id = app_current_merchant() OR app_cross_tenant())
    WITH CHECK (merchant_id = app_current_merchant() OR app_cross_tenant());
CREATE POLICY tenant_isolation ON payment_status_history
    USING (merchant_id = app_current_merchant() OR app_cross_tenant())
    WITH CHECK (merchant_id = app_current_merchant() OR app_cross_tenant());
CREATE POLICY tenant_isolation ON idempotency_keys
    USING (merchant_id = app_current_merchant() OR app_cross_tenant())
    WITH CHECK (merchant_id = app_current_merchant() OR app_cross_tenant());

-- -----------------------------------------------------------------------------
-- Privileges: no DELETE on money tables; outbox is insert-only.
-- -----------------------------------------------------------------------------
GRANT SELECT, INSERT, UPDATE ON payments, refunds, payouts TO payment_app;
GRANT SELECT, INSERT ON payment_status_history TO payment_app;
GRANT SELECT, INSERT, DELETE ON idempotency_keys TO payment_app;
GRANT SELECT, INSERT, UPDATE ON merchant_config TO payment_app;
GRANT SELECT, INSERT, DELETE ON processed_events TO payment_app;
GRANT INSERT ON outbox TO payment_app;
GRANT EXECUTE ON FUNCTION purge_idempotency_keys(interval, int) TO payment_app;

GRANT SELECT ON outbox TO debezium;
-- Debezium reads the parent table; partitions are published through it.
CREATE PUBLICATION payguard_outbox FOR TABLE outbox WITH (publish = 'insert', publish_via_partition_root = true);
