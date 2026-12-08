-- Roles and row policies (ADR-0013 layer 4). Users (with passwords from the secrets
-- manager) are created by the platform, then granted one of these roles.
--
--   payguard_ingest           analytics-ingestor: INSERT (MVs need INSERT on their targets)
--   payguard_merchant_reader  analytics-api for merchant users: merchant tables only, rows
--                             filtered by the per-query setting SQL_payguard_merchant_id
--   payguard_ops_reader       analytics-api for ops users: everything (reads are audit-logged)
--
-- A merchant query without SQL_payguard_merchant_id fails (getSetting throws): fail closed.

CREATE ROLE IF NOT EXISTS payguard_ingest;
CREATE ROLE IF NOT EXISTS payguard_merchant_reader;
CREATE ROLE IF NOT EXISTS payguard_ops_reader;

GRANT INSERT, SELECT ON payguard.* TO payguard_ingest;
GRANT SELECT ON payguard.* TO payguard_ops_reader;
GRANT SELECT ON payguard.payment_events        TO payguard_merchant_reader;
GRANT SELECT ON payguard.payments_latest       TO payguard_merchant_reader;
GRANT SELECT ON payguard.fraud_decisions       TO payguard_merchant_reader;
GRANT SELECT ON payguard.webhook_deliveries    TO payguard_merchant_reader;
GRANT SELECT ON payguard.ledger_lines          TO payguard_merchant_reader;
GRANT SELECT ON payguard.merchant_minute_stats TO payguard_merchant_reader;
GRANT SELECT ON payguard.merchant_hour_stats   TO payguard_merchant_reader;
-- platform_* tables: deliberately NOT granted to merchants (they aggregate all tenants).

-- Row policies: merchants see their rows; ops and ingest see everything.
CREATE ROW POLICY IF NOT EXISTS tenant ON payguard.payment_events
    USING merchant_id = toUUID(getSetting('SQL_payguard_merchant_id')) TO payguard_merchant_reader;
CREATE ROW POLICY IF NOT EXISTS tenant ON payguard.payments_latest
    USING merchant_id = toUUID(getSetting('SQL_payguard_merchant_id')) TO payguard_merchant_reader;
CREATE ROW POLICY IF NOT EXISTS tenant ON payguard.fraud_decisions
    USING merchant_id = toUUID(getSetting('SQL_payguard_merchant_id')) TO payguard_merchant_reader;
CREATE ROW POLICY IF NOT EXISTS tenant ON payguard.webhook_deliveries
    USING merchant_id = toUUID(getSetting('SQL_payguard_merchant_id')) TO payguard_merchant_reader;
CREATE ROW POLICY IF NOT EXISTS tenant ON payguard.ledger_lines
    USING merchant_id = toUUID(getSetting('SQL_payguard_merchant_id')) TO payguard_merchant_reader;
CREATE ROW POLICY IF NOT EXISTS tenant ON payguard.merchant_minute_stats
    USING merchant_id = toUUID(getSetting('SQL_payguard_merchant_id')) TO payguard_merchant_reader;
CREATE ROW POLICY IF NOT EXISTS tenant ON payguard.merchant_hour_stats
    USING merchant_id = toUUID(getSetting('SQL_payguard_merchant_id')) TO payguard_merchant_reader;

-- Once a table has any row policy, users without a matching policy see nothing,
-- so ops and ingest need explicit allow-all policies on the same tables.
CREATE ROW POLICY IF NOT EXISTS allow_all ON payguard.payment_events        USING 1 TO payguard_ops_reader, payguard_ingest;
CREATE ROW POLICY IF NOT EXISTS allow_all ON payguard.payments_latest       USING 1 TO payguard_ops_reader, payguard_ingest;
CREATE ROW POLICY IF NOT EXISTS allow_all ON payguard.fraud_decisions       USING 1 TO payguard_ops_reader, payguard_ingest;
CREATE ROW POLICY IF NOT EXISTS allow_all ON payguard.webhook_deliveries    USING 1 TO payguard_ops_reader, payguard_ingest;
CREATE ROW POLICY IF NOT EXISTS allow_all ON payguard.ledger_lines          USING 1 TO payguard_ops_reader, payguard_ingest;
CREATE ROW POLICY IF NOT EXISTS allow_all ON payguard.merchant_minute_stats USING 1 TO payguard_ops_reader, payguard_ingest;
CREATE ROW POLICY IF NOT EXISTS allow_all ON payguard.merchant_hour_stats   USING 1 TO payguard_ops_reader, payguard_ingest;
