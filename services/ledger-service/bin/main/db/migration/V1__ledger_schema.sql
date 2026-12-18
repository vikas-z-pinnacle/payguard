-- =============================================================================
-- ledger-service: double-entry, append-only, event-sourced (ADR-0010).
-- Roles: ledger_owner (migrations), ledger_app (runtime), debezium.
-- =============================================================================

CREATE TABLE ledger_accounts (
    id            uuid        NOT NULL,
    merchant_id   uuid,                       -- NULL for platform accounts
    account_type  text        NOT NULL,
    currency      char(3)     NOT NULL,
    normal_side   char(1)     NOT NULL,       -- 'D' debit-normal (assets), 'C' credit-normal (liabilities, revenue)
    status        text        NOT NULL DEFAULT 'ACTIVE',
    created_at    timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT ledger_accounts_pk PRIMARY KEY (id),
    CONSTRAINT ledger_accounts_unique UNIQUE NULLS NOT DISTINCT (merchant_id, account_type, currency),
    CONSTRAINT ledger_accounts_type_chk CHECK (account_type IN (
        'merchant_pending', 'merchant_available', 'merchant_reserved', 'merchant_refunds_payable',
        'platform_acquirer_receivable', 'platform_fees_revenue', 'platform_payouts_in_transit')),
    CONSTRAINT ledger_accounts_owner_chk CHECK ((merchant_id IS NULL) = (account_type LIKE 'platform\_%')),
    CONSTRAINT ledger_accounts_side_chk CHECK (normal_side IN ('D', 'C')),
    CONSTRAINT ledger_accounts_status_chk CHECK (status IN ('ACTIVE', 'FROZEN')),
    CONSTRAINT ledger_accounts_currency_chk CHECK (currency ~ '^[A-Z]{3}$')
);

-- -----------------------------------------------------------------------------
-- Journal: the event log. id = uuidv7_derived(source_id, posting_type), so a
-- replayed event produces the same primary key and is rejected (ADR-0022).
-- -----------------------------------------------------------------------------
CREATE TABLE journal_entries (
    id            uuid        NOT NULL,
    merchant_id   uuid        NOT NULL,
    source_type   text        NOT NULL,
    source_id     uuid        NOT NULL,
    posting_type  text        NOT NULL,
    description   text,
    occurred_at   timestamptz NOT NULL,
    created_at    timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT journal_entries_pk PRIMARY KEY (id),
    CONSTRAINT journal_entries_source_type_chk CHECK (source_type IN ('payment', 'refund', 'payout', 'settlement', 'adjustment')),
    CONSTRAINT journal_entries_posting_type_chk CHECK (posting_type IN (
        'capture', 'refund', 'reversal', 'payout_reserve', 'payout_release', 'payout_settle', 'settlement', 'adjustment')),
    CONSTRAINT journal_entries_id_derived_chk CHECK (id = uuidv7_derived(source_id, posting_type))
) PARTITION BY RANGE (id);

CREATE INDEX journal_entries_merchant_idx ON journal_entries (merchant_id, id DESC);
CREATE INDEX journal_entries_source_idx ON journal_entries (source_id);

CREATE TABLE journal_lines (
    entry_id      uuid        NOT NULL,
    line_no       smallint    NOT NULL,
    account_id    uuid        NOT NULL,
    merchant_id   uuid        NOT NULL,       -- denormalised for RLS and per-merchant queries
    direction     char(1)     NOT NULL,
    amount_minor  bigint      NOT NULL,
    currency      char(3)     NOT NULL,
    -- When the line was written. Balances use THIS as the watermark, not entry_id:
    -- derived entry ids follow the source's creation time, so a late capture of an old
    -- payment has an "old" id but a new posted_at.
    posted_at     timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT journal_lines_pk PRIMARY KEY (entry_id, line_no),
    CONSTRAINT journal_lines_entry_fk FOREIGN KEY (entry_id) REFERENCES journal_entries (id),
    CONSTRAINT journal_lines_account_fk FOREIGN KEY (account_id) REFERENCES ledger_accounts (id),
    CONSTRAINT journal_lines_direction_chk CHECK (direction IN ('D', 'C')),
    CONSTRAINT journal_lines_amount_chk CHECK (amount_minor > 0)
) PARTITION BY RANGE (entry_id);

-- Balance computation: lines of one account posted after a snapshot's cutoff.
CREATE INDEX journal_lines_account_posted_idx ON journal_lines (account_id, posted_at);

-- -----------------------------------------------------------------------------
-- Invariant: every entry has >= 2 lines and balances per currency; each line's
-- currency matches its account. Checked at COMMIT (deferred), so the entry and
-- its lines can be inserted in any order inside one transaction.
-- -----------------------------------------------------------------------------
CREATE FUNCTION ledger_check_entry_balanced() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    v_lines      int;
    v_unbalanced int;
    v_mismatch   int;
BEGIN
    SELECT count(*) INTO v_lines FROM journal_lines WHERE entry_id = NEW.id;
    IF v_lines < 2 THEN
        RAISE EXCEPTION 'journal entry % has % line(s); at least 2 required', NEW.id, v_lines
            USING ERRCODE = 'check_violation';
    END IF;

    SELECT count(*) INTO v_unbalanced FROM (
        SELECT currency
        FROM journal_lines WHERE entry_id = NEW.id
        GROUP BY currency
        HAVING sum(CASE direction WHEN 'D' THEN amount_minor ELSE 0 END)
            <> sum(CASE direction WHEN 'C' THEN amount_minor ELSE 0 END)
    ) unbalanced;
    IF v_unbalanced > 0 THEN
        RAISE EXCEPTION 'journal entry % is not balanced (debits <> credits)', NEW.id
            USING ERRCODE = 'check_violation';
    END IF;

    SELECT count(*) INTO v_mismatch
    FROM journal_lines l JOIN ledger_accounts a ON a.id = l.account_id
    WHERE l.entry_id = NEW.id AND (a.currency <> l.currency OR a.merchant_id IS DISTINCT FROM
        CASE WHEN a.account_type LIKE 'platform\_%' THEN NULL ELSE l.merchant_id END);
    IF v_mismatch > 0 THEN
        RAISE EXCEPTION 'journal entry % has lines whose currency or merchant does not match the account', NEW.id
            USING ERRCODE = 'check_violation';
    END IF;

    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER journal_entries_balanced
    AFTER INSERT ON journal_entries
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION ledger_check_entry_balanced();

-- Append-only: corrections are reversing entries, never edits (ADR-0010).
-- Retention uses DETACH/DROP PARTITION (DDL), which these triggers don't block.
CREATE FUNCTION ledger_reject_mutation() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'ledger table % is append-only: % is not allowed', TG_TABLE_NAME, TG_OP
        USING ERRCODE = 'insufficient_privilege';
END;
$$;

CREATE TRIGGER journal_entries_append_only BEFORE UPDATE OR DELETE ON journal_entries
    FOR EACH ROW EXECUTE FUNCTION ledger_reject_mutation();
CREATE TRIGGER journal_lines_append_only BEFORE UPDATE OR DELETE ON journal_lines
    FOR EACH ROW EXECUTE FUNCTION ledger_reject_mutation();
CREATE TRIGGER journal_entries_no_truncate BEFORE TRUNCATE ON journal_entries
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_mutation();
CREATE TRIGGER journal_lines_no_truncate BEFORE TRUNCATE ON journal_lines
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_reject_mutation();

-- -----------------------------------------------------------------------------
-- Balances: snapshots + an asynchronously maintained display projection.
-- Strongly consistent reads (payout reservation) = snapshot + lines since it,
-- under a row lock on the merchant's available account (ADR-0010).
-- -----------------------------------------------------------------------------
-- as_of is a posting-time cutoff that lags real time by >= 5 minutes. Ledger
-- transactions are capped at seconds (statement_timeout), so no line can commit
-- later with posted_at <= as_of. The snapshot then covers exactly posted_at <= as_of.
CREATE TABLE balance_snapshots (
    account_id     uuid        NOT NULL,
    as_of          timestamptz NOT NULL,
    balance_minor  bigint      NOT NULL,     -- signed in the account's normal side
    created_at     timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT balance_snapshots_pk PRIMARY KEY (account_id, as_of),
    CONSTRAINT balance_snapshots_account_fk FOREIGN KEY (account_id) REFERENCES ledger_accounts (id),
    CONSTRAINT balance_snapshots_lag_chk CHECK (as_of <= created_at - interval '5 minutes')
);

CREATE TABLE account_balances (
    account_id     uuid        NOT NULL,
    merchant_id    uuid,
    balance_minor  bigint      NOT NULL,
    as_of          timestamptz NOT NULL,     -- projection is current up to this posting time
    updated_at     timestamptz NOT NULL,
    CONSTRAINT account_balances_pk PRIMARY KEY (account_id),
    CONSTRAINT account_balances_account_fk FOREIGN KEY (account_id) REFERENCES ledger_accounts (id)
);

-- Balance of an account = latest snapshot + signed sum of later lines.
CREATE FUNCTION ledger_account_balance(p_account_id uuid) RETURNS bigint
LANGUAGE sql STABLE AS $$
    WITH acct AS (
        SELECT normal_side FROM ledger_accounts WHERE id = p_account_id
    ), snap AS (
        SELECT as_of, balance_minor FROM balance_snapshots
        WHERE account_id = p_account_id
        ORDER BY as_of DESC LIMIT 1
    )
    SELECT coalesce((SELECT balance_minor FROM snap), 0)
         + coalesce(sum(CASE WHEN l.direction = acct.normal_side THEN l.amount_minor ELSE -l.amount_minor END), 0)
    FROM acct
    LEFT JOIN journal_lines l
           ON l.account_id = p_account_id
          AND l.posted_at > coalesce((SELECT as_of FROM snap), '-infinity'::timestamptz)
    GROUP BY acct.normal_side
$$;

CREATE TABLE payout_reservations (
    payout_id         uuid        NOT NULL,
    merchant_id       uuid        NOT NULL,
    reserve_entry_id  uuid        NOT NULL,
    amount_minor      bigint      NOT NULL,
    currency          char(3)     NOT NULL,
    status            text        NOT NULL,
    created_at        timestamptz NOT NULL DEFAULT now(),
    updated_at        timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT payout_reservations_pk PRIMARY KEY (payout_id),
    CONSTRAINT payout_reservations_status_chk CHECK (status IN ('RESERVED', 'RELEASED', 'SETTLED')),
    CONSTRAINT payout_reservations_amount_chk CHECK (amount_minor > 0)
);

-- Tamper evidence: daily hash chain over entries (ADR-0010). Copied to WORM storage.
CREATE TABLE ledger_day_digests (
    day              date        NOT NULL,
    entry_count      bigint      NOT NULL,
    digest           bytea       NOT NULL,
    previous_digest  bytea,
    computed_at      timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT ledger_day_digests_pk PRIMARY KEY (day)
);

-- Outbox (ADR-0005): JournalEntryPosted, LedgerPostingRejected.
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

-- Ledger partitions follow the SOURCE's creation month (derived ids carry the source timestamp).
SELECT create_monthly_uuidv7_partitions('journal_entries', (date_trunc('month', now()) - interval '1 month')::date, 14);
SELECT create_monthly_uuidv7_partitions('journal_lines',   (date_trunc('month', now()) - interval '1 month')::date, 14);
SELECT create_daily_uuidv7_partitions('outbox', (now() - interval '1 day')::date, 16);

-- -----------------------------------------------------------------------------
-- Row-level security: merchants read only their accounts/entries (GET /v1/balance);
-- platform accounts are visible only to cross-tenant (ops/system) sessions.
-- -----------------------------------------------------------------------------
ALTER TABLE ledger_accounts  ENABLE ROW LEVEL SECURITY;
ALTER TABLE journal_entries  ENABLE ROW LEVEL SECURITY;
ALTER TABLE journal_lines    ENABLE ROW LEVEL SECURITY;
ALTER TABLE account_balances ENABLE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON ledger_accounts
    USING (merchant_id = app_current_merchant() OR app_cross_tenant())
    WITH CHECK (app_cross_tenant());
CREATE POLICY tenant_isolation ON journal_entries
    USING (merchant_id = app_current_merchant() OR app_cross_tenant())
    WITH CHECK (app_cross_tenant());
CREATE POLICY tenant_isolation ON journal_lines
    USING (merchant_id = app_current_merchant() OR app_cross_tenant())
    WITH CHECK (app_cross_tenant());
CREATE POLICY tenant_isolation ON account_balances
    USING (merchant_id = app_current_merchant() OR app_cross_tenant())
    WITH CHECK (app_cross_tenant());

-- Postings run as system work (cross-tenant), reads as the merchant.
GRANT SELECT, INSERT ON journal_entries, journal_lines TO ledger_app;          -- no UPDATE/DELETE: append-only
GRANT SELECT, INSERT, UPDATE ON ledger_accounts, account_balances, payout_reservations TO ledger_app;
GRANT SELECT, INSERT ON balance_snapshots, ledger_day_digests TO ledger_app;
GRANT INSERT ON outbox TO ledger_app;
GRANT SELECT ON outbox TO debezium;
CREATE PUBLICATION payguard_outbox FOR TABLE outbox WITH (publish = 'insert', publish_via_partition_root = true);
