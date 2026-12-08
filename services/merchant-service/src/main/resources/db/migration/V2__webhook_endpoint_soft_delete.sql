-- Webhook endpoints are soft-deleted: the row (and its audit trail) stays, the endpoint stops
-- receiving events, and a tombstone goes to merchants.webhook-endpoint.state.v1. merchant_app has
-- no DELETE grant on purpose (ADR-0026).
ALTER TABLE webhook_endpoints DROP CONSTRAINT webhook_endpoints_status_chk;
ALTER TABLE webhook_endpoints ADD CONSTRAINT webhook_endpoints_status_chk
    CHECK (status IN ('ENABLED', 'DISABLED', 'DISABLED_FAILING', 'DELETED'));
ALTER TABLE webhook_endpoints ADD COLUMN deleted_at timestamptz;
ALTER TABLE webhook_endpoints ADD CONSTRAINT webhook_endpoints_deleted_chk CHECK ((status = 'DELETED') = (deleted_at IS NOT NULL));
