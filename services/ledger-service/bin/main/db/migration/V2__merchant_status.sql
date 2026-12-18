-- Projection of merchants.merchant.state.v1. Needed because a merchant can be frozen before it
-- has any ledger accounts, so the status can't live only on ledger_accounts rows.
-- A FROZEN merchant's captures are rejected (LedgerPostingRejected -> compensation, ADR-0003).
CREATE TABLE merchant_status (
    merchant_id  uuid        NOT NULL,
    status       text        NOT NULL,
    version      bigint      NOT NULL,
    updated_at   timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT merchant_status_pk PRIMARY KEY (merchant_id),
    CONSTRAINT merchant_status_chk CHECK (status IN ('ACTIVE', 'SUSPENDED', 'FROZEN', 'CLOSED'))
);

GRANT SELECT, INSERT, UPDATE ON merchant_status TO ledger_app;
