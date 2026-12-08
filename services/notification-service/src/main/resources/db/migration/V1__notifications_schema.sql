-- =============================================================================
-- notification-service: webhook events, deliveries (durable retry schedule up to
-- 72 h, ADR-0006), attempt log, endpoint health.
-- No outbox: WebhookDeliveryAttempted is analytics-only and published directly
-- (best effort, like fraud decisions). The attempt log below is the system of record.
-- Roles: notification_owner (migrations), notification_app (runtime).
-- =============================================================================

-- Local projection of merchants.webhook-endpoint.state.v1 (compacted topic).
CREATE TABLE endpoint_projection (
    endpoint_id     uuid        NOT NULL,
    merchant_id     uuid        NOT NULL,
    url             text        NOT NULL,
    enabled_events  text[]      NOT NULL,
    status          text        NOT NULL,
    secret_version  integer     NOT NULL,
    version         bigint      NOT NULL,
    updated_at      timestamptz NOT NULL,
    CONSTRAINT endpoint_projection_pk PRIMARY KEY (endpoint_id)
);
CREATE INDEX endpoint_projection_merchant_idx ON endpoint_projection (merchant_id) WHERE status = 'ENABLED';

-- The webhook body merchants receive (rendered once, delivered to N endpoints).
-- event_id = the source Kafka event's event_id, so a re-consumed event is a no-op.
CREATE TABLE webhook_events (
    event_id      uuid        NOT NULL,
    merchant_id   uuid        NOT NULL,
    event_type    text        NOT NULL,
    api_version   text        NOT NULL,
    payload       jsonb       NOT NULL,
    created_at    timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT webhook_events_pk PRIMARY KEY (event_id)
) PARTITION BY RANGE (event_id);

-- One delivery per (event, endpoint). id = uuidv7_derived(event_id, endpoint_id::text),
-- so the same event never schedules a second delivery to the same endpoint (ADR-0022).
CREATE TABLE webhook_deliveries (
    id                 uuid        NOT NULL,
    event_id           uuid        NOT NULL,
    endpoint_id        uuid        NOT NULL,
    merchant_id        uuid        NOT NULL,
    status             text        NOT NULL DEFAULT 'PENDING',
    attempt_count      smallint    NOT NULL DEFAULT 0,
    next_attempt_at    timestamptz NOT NULL DEFAULT now(),
    lease_expires_at   timestamptz,
    last_http_status   smallint,
    last_error_code    text,
    last_attempt_at    timestamptz,
    created_at         timestamptz NOT NULL DEFAULT now(),
    updated_at         timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT webhook_deliveries_pk PRIMARY KEY (id),
    CONSTRAINT webhook_deliveries_status_chk CHECK (status IN (
        'PENDING', 'IN_FLIGHT', 'SUCCEEDED', 'FAILED_RETRYING', 'EXHAUSTED', 'CANCELED')),
    CONSTRAINT webhook_deliveries_lease_chk CHECK ((status = 'IN_FLIGHT') = (lease_expires_at IS NOT NULL)),
    CONSTRAINT webhook_deliveries_id_derived_chk CHECK (id = uuidv7_derived(event_id, endpoint_id::text))
) PARTITION BY RANGE (id);

-- Scheduler: "due now" scan; claimed with FOR UPDATE SKIP LOCKED.
CREATE INDEX webhook_deliveries_due_idx ON webhook_deliveries (next_attempt_at)
    WHERE status IN ('PENDING', 'FAILED_RETRYING');
-- Lease recovery for crashed workers.
CREATE INDEX webhook_deliveries_inflight_idx ON webhook_deliveries (lease_expires_at) WHERE status = 'IN_FLIGHT';
CREATE INDEX webhook_deliveries_endpoint_idx ON webhook_deliveries (endpoint_id, status);
CREATE INDEX webhook_deliveries_merchant_idx ON webhook_deliveries (merchant_id, id DESC);
CREATE INDEX webhook_deliveries_event_idx ON webhook_deliveries (event_id);

CREATE TABLE webhook_attempts (
    delivery_id       uuid        NOT NULL,
    attempt           smallint    NOT NULL,
    merchant_id       uuid        NOT NULL,
    started_at        timestamptz NOT NULL,
    duration_ms       integer     NOT NULL,
    http_status       smallint,
    error_code        text,
    response_excerpt  text,                  -- first 256 chars, for the merchant's delivery log
    CONSTRAINT webhook_attempts_pk PRIMARY KEY (delivery_id, attempt),
    CONSTRAINT webhook_attempts_excerpt_chk CHECK (response_excerpt IS NULL OR char_length(response_excerpt) <= 256)
) PARTITION BY RANGE (delivery_id);

-- Per-endpoint health: consecutive failures drive auto-disable and storm control.
CREATE TABLE endpoint_health (
    endpoint_id            uuid        NOT NULL,
    merchant_id            uuid        NOT NULL,
    consecutive_failures   integer     NOT NULL DEFAULT 0,
    last_success_at        timestamptz,
    last_failure_at        timestamptz,
    circuit_open_until     timestamptz,     -- deliveries to this endpoint wait until then
    disabled_at            timestamptz,
    CONSTRAINT endpoint_health_pk PRIMARY KEY (endpoint_id)
);

-- Retention: 30 days (ADR-0021). Daily partitions, dropped by a scheduled job.
SELECT create_daily_uuidv7_partitions('webhook_events',     (now() - interval '1 day')::date, 16);
SELECT create_daily_uuidv7_partitions('webhook_deliveries', (now() - interval '1 day')::date, 16);
SELECT create_daily_uuidv7_partitions('webhook_attempts',   (now() - interval '1 day')::date, 16);

ALTER TABLE webhook_events     ENABLE ROW LEVEL SECURITY;
ALTER TABLE webhook_deliveries ENABLE ROW LEVEL SECURITY;
ALTER TABLE webhook_attempts   ENABLE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON webhook_events
    USING (merchant_id = app_current_merchant() OR app_cross_tenant())
    WITH CHECK (merchant_id = app_current_merchant() OR app_cross_tenant());
CREATE POLICY tenant_isolation ON webhook_deliveries
    USING (merchant_id = app_current_merchant() OR app_cross_tenant())
    WITH CHECK (merchant_id = app_current_merchant() OR app_cross_tenant());
CREATE POLICY tenant_isolation ON webhook_attempts
    USING (merchant_id = app_current_merchant() OR app_cross_tenant())
    WITH CHECK (merchant_id = app_current_merchant() OR app_cross_tenant());

GRANT SELECT, INSERT, UPDATE ON endpoint_projection, webhook_deliveries, endpoint_health TO notification_app;
GRANT SELECT, INSERT ON webhook_events, webhook_attempts TO notification_app;
