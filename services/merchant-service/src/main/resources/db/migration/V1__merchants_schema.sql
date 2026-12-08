-- =============================================================================
-- merchant-service: merchants, members, API keys, webhook endpoints, bank accounts.
-- Secrets (API-key HMAC secrets, webhook signing secrets, bank details) are stored
-- only as KMS envelope-encrypted ciphertext (ADR-0013).
-- Roles: merchant_owner (migrations), merchant_app (runtime), debezium.
-- =============================================================================

CREATE TABLE merchants (
    id                         uuid        NOT NULL,
    legal_name                 text        NOT NULL,
    display_name               text        NOT NULL,
    country                    char(2)     NOT NULL,
    default_currency           char(3)     NOT NULL,
    mcc                        char(4)     NOT NULL,           -- merchant category code
    website                    text,
    status                     text        NOT NULL DEFAULT 'ACTIVE',
    fraud_fallback_mode        text        NOT NULL DEFAULT 'THRESHOLD',
    fraud_fallback_threshold   bigint      NOT NULL DEFAULT 20000,   -- 200.00 in minor units
    fraud_review_score         smallint    NOT NULL DEFAULT 60,
    fraud_decline_score        smallint    NOT NULL DEFAULT 85,
    payouts_enabled            boolean     NOT NULL DEFAULT false,
    rate_limit_per_second      integer     NOT NULL DEFAULT 100,
    version                    integer     NOT NULL DEFAULT 0,
    created_at                 timestamptz NOT NULL DEFAULT now(),
    updated_at                 timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT merchants_pk PRIMARY KEY (id),
    CONSTRAINT merchants_status_chk CHECK (status IN ('ACTIVE', 'SUSPENDED', 'FROZEN', 'CLOSED')),
    CONSTRAINT merchants_fallback_chk CHECK (fraud_fallback_mode IN ('THRESHOLD', 'ALLOW_ALL', 'DECLINE_ALL')),
    CONSTRAINT merchants_scores_chk CHECK (
        fraud_review_score BETWEEN 0 AND 100
        AND fraud_decline_score BETWEEN 0 AND 100
        AND fraud_review_score < fraud_decline_score),
    CONSTRAINT merchants_country_chk CHECK (country ~ '^[A-Z]{2}$'),
    CONSTRAINT merchants_currency_chk CHECK (default_currency ~ '^[A-Z]{3}$'),
    CONSTRAINT merchants_mcc_chk CHECK (mcc ~ '^[0-9]{4}$'),
    CONSTRAINT merchants_rate_chk CHECK (rate_limit_per_second BETWEEN 1 AND 5000)
);

-- Dashboard users (identities live in Keycloak; membership and role per merchant live here).
CREATE TABLE merchant_members (
    merchant_id   uuid        NOT NULL,
    user_subject  text        NOT NULL,     -- OIDC "sub"
    role          text        NOT NULL,
    created_at    timestamptz NOT NULL DEFAULT now(),
    created_by    text        NOT NULL,
    CONSTRAINT merchant_members_pk PRIMARY KEY (merchant_id, user_subject),
    CONSTRAINT merchant_members_merchant_fk FOREIGN KEY (merchant_id) REFERENCES merchants (id),
    CONSTRAINT merchant_members_role_chk CHECK (role IN ('MERCHANT_ADMIN', 'MERCHANT_DEVELOPER', 'MERCHANT_ANALYST'))
);
CREATE INDEX merchant_members_subject_idx ON merchant_members (user_subject);

-- HMAC API keys (ADR-0013). id is the public key id sent in the Authorization header.
CREATE TABLE api_keys (
    id                 text        NOT NULL,
    merchant_id        uuid        NOT NULL,
    mode               text        NOT NULL,
    scopes             text[]      NOT NULL,
    secret_ciphertext  bytea       NOT NULL,     -- envelope-encrypted HMAC secret
    secret_kek_id      text        NOT NULL,     -- KMS key (version) that wraps the data key
    secret_hint        char(4)     NOT NULL,     -- last 4 chars, shown in the dashboard
    status             text        NOT NULL DEFAULT 'ACTIVE',
    description        text,
    created_by         text        NOT NULL,
    created_at         timestamptz NOT NULL DEFAULT now(),
    expires_at         timestamptz,
    revoked_at         timestamptz,
    version            integer     NOT NULL DEFAULT 0,
    CONSTRAINT api_keys_pk PRIMARY KEY (id),
    CONSTRAINT api_keys_merchant_fk FOREIGN KEY (merchant_id) REFERENCES merchants (id),
    CONSTRAINT api_keys_id_chk CHECK (id ~ '^pk_(live|test)_[0-9A-Za-z]{24}$'),
    CONSTRAINT api_keys_mode_chk CHECK (mode IN ('live', 'test') AND id LIKE 'pk\_' || mode || '\_%'),
    CONSTRAINT api_keys_scopes_chk CHECK (
        cardinality(scopes) > 0
        AND scopes <@ ARRAY['payments:write', 'refunds:write', 'payouts:write', 'read']::text[]),
    CONSTRAINT api_keys_status_chk CHECK (status IN ('ACTIVE', 'REVOKED', 'EXPIRED')),
    CONSTRAINT api_keys_revoked_chk CHECK ((status = 'REVOKED') = (revoked_at IS NOT NULL))
);
CREATE INDEX api_keys_merchant_idx ON api_keys (merchant_id, created_at DESC);

CREATE TABLE webhook_endpoints (
    id                           uuid        NOT NULL,
    merchant_id                  uuid        NOT NULL,
    url                          text        NOT NULL,
    description                  text,
    enabled_events               text[]      NOT NULL,
    status                       text        NOT NULL DEFAULT 'ENABLED',
    secret_ciphertext            bytea       NOT NULL,
    secret_kek_id                text        NOT NULL,
    secret_version               integer     NOT NULL DEFAULT 1,
    previous_secret_ciphertext   bytea,                  -- valid until previous_secret_expires_at (rotation overlap)
    previous_secret_expires_at   timestamptz,
    created_at                   timestamptz NOT NULL DEFAULT now(),
    updated_at                   timestamptz NOT NULL DEFAULT now(),
    version                      integer     NOT NULL DEFAULT 0,
    CONSTRAINT webhook_endpoints_pk PRIMARY KEY (id),
    CONSTRAINT webhook_endpoints_merchant_fk FOREIGN KEY (merchant_id) REFERENCES merchants (id),
    CONSTRAINT webhook_endpoints_url_chk CHECK (url ~ '^https://[^\s/$.?#].[^\s]*$' AND char_length(url) <= 2048),
    CONSTRAINT webhook_endpoints_events_chk CHECK (cardinality(enabled_events) > 0),
    CONSTRAINT webhook_endpoints_status_chk CHECK (status IN ('ENABLED', 'DISABLED', 'DISABLED_FAILING')),
    CONSTRAINT webhook_endpoints_rotation_chk CHECK ((previous_secret_ciphertext IS NULL) = (previous_secret_expires_at IS NULL))
);
CREATE INDEX webhook_endpoints_merchant_idx ON webhook_endpoints (merchant_id);

CREATE TABLE bank_accounts (
    id                     uuid        NOT NULL,
    merchant_id            uuid        NOT NULL,
    country                char(2)     NOT NULL,
    currency               char(3)     NOT NULL,
    holder_name_enc        bytea       NOT NULL,
    account_number_enc     bytea       NOT NULL,
    account_last4          char(4)     NOT NULL,
    routing_code           text        NOT NULL,     -- IFSC, sort code, ABA routing number
    status                 text        NOT NULL DEFAULT 'PENDING_VERIFICATION',
    created_at             timestamptz NOT NULL DEFAULT now(),
    version                integer     NOT NULL DEFAULT 0,
    CONSTRAINT bank_accounts_pk PRIMARY KEY (id),
    CONSTRAINT bank_accounts_merchant_fk FOREIGN KEY (merchant_id) REFERENCES merchants (id),
    CONSTRAINT bank_accounts_status_chk CHECK (status IN ('PENDING_VERIFICATION', 'VERIFIED', 'DISABLED'))
);
CREATE INDEX bank_accounts_merchant_idx ON bank_accounts (merchant_id);

-- Outbox: MerchantState, WebhookEndpointState, AuditEventRecorded. Low volume.
CREATE TABLE outbox (
    id              uuid        NOT NULL,
    aggregate_type  text        NOT NULL,
    aggregate_id    uuid        NOT NULL,
    event_type      text        NOT NULL,
    payload         bytea,                     -- NULL = tombstone (deleted webhook endpoint on a compacted topic)
    headers         jsonb       NOT NULL DEFAULT '{}'::jsonb,
    created_at      timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT outbox_pk PRIMARY KEY (id)
) PARTITION BY RANGE (id);

SELECT create_daily_uuidv7_partitions('outbox', (now() - interval '1 day')::date, 16);

-- Row-level security: dashboard requests run as the merchant.
ALTER TABLE merchants         ENABLE ROW LEVEL SECURITY;
ALTER TABLE merchant_members  ENABLE ROW LEVEL SECURITY;
ALTER TABLE api_keys          ENABLE ROW LEVEL SECURITY;
ALTER TABLE webhook_endpoints ENABLE ROW LEVEL SECURITY;
ALTER TABLE bank_accounts     ENABLE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON merchants
    USING (id = app_current_merchant() OR app_cross_tenant())
    WITH CHECK (id = app_current_merchant() OR app_cross_tenant());
CREATE POLICY tenant_isolation ON merchant_members
    USING (merchant_id = app_current_merchant() OR app_cross_tenant())
    WITH CHECK (merchant_id = app_current_merchant() OR app_cross_tenant());
CREATE POLICY tenant_isolation ON api_keys
    USING (merchant_id = app_current_merchant() OR app_cross_tenant())
    WITH CHECK (merchant_id = app_current_merchant() OR app_cross_tenant());
CREATE POLICY tenant_isolation ON webhook_endpoints
    USING (merchant_id = app_current_merchant() OR app_cross_tenant())
    WITH CHECK (merchant_id = app_current_merchant() OR app_cross_tenant());
CREATE POLICY tenant_isolation ON bank_accounts
    USING (merchant_id = app_current_merchant() OR app_cross_tenant())
    WITH CHECK (merchant_id = app_current_merchant() OR app_cross_tenant());

GRANT SELECT, INSERT, UPDATE ON merchants, api_keys, webhook_endpoints, bank_accounts TO merchant_app;
GRANT SELECT, INSERT, DELETE ON merchant_members TO merchant_app;
GRANT INSERT ON outbox TO merchant_app;
GRANT SELECT ON outbox TO debezium;
CREATE PUBLICATION payguard_outbox FOR TABLE outbox WITH (publish = 'insert', publish_via_partition_root = true);
