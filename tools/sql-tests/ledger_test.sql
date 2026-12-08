-- Contract tests for the ledger schema. Run as ledger_app.
\set ON_ERROR_STOP on
\set QUIET on

-- Postings are system work (cross-tenant session).
SET app.cross_tenant = 'on';

INSERT INTO ledger_accounts (id, merchant_id, account_type, currency, normal_side) VALUES
  ('00000000-0000-7000-8000-000000000001', NULL, 'platform_acquirer_receivable', 'INR', 'D'),
  ('00000000-0000-7000-8000-000000000002', NULL, 'platform_fees_revenue',        'INR', 'C'),
  ('00000000-0000-7000-8000-000000000003', '0193a1b2-0000-7000-8000-0000000000aa', 'merchant_pending', 'INR', 'C'),
  ('00000000-0000-7000-8000-000000000004', '0193a1b2-0000-7000-8000-0000000000bb', 'merchant_pending', 'INR', 'C');

-- App roles have no TEMP privilege, so test ids live in session settings; `src` is a view over them.
SELECT set_config('test.payment_1', uuidv7_derived(uuidv7_floor(now()), 'payment-1')::text, false) AS _ \gset
SELECT set_config('test.payment_old', uuidv7_derived(uuidv7_floor(now() - interval '25 days'), 'payment-old')::text, false) AS _ \gset

-- 1. A balanced capture entry (100.00 captured, 3.00 fee) commits.
BEGIN;
INSERT INTO journal_entries (id, merchant_id, source_type, source_id, posting_type, occurred_at)
SELECT uuidv7_derived(payment_1, 'capture'), '0193a1b2-0000-7000-8000-0000000000aa', 'payment', payment_1, 'capture', now() FROM (SELECT current_setting('test.payment_1')::uuid AS payment_1, current_setting('test.payment_old')::uuid AS payment_old) src;
INSERT INTO journal_lines (entry_id, line_no, account_id, merchant_id, direction, amount_minor, currency)
SELECT uuidv7_derived(payment_1, 'capture'), n, acct, '0193a1b2-0000-7000-8000-0000000000aa', dir, amt, 'INR'
FROM (SELECT current_setting('test.payment_1')::uuid AS payment_1, current_setting('test.payment_old')::uuid AS payment_old) src, (VALUES (1, '00000000-0000-7000-8000-000000000001'::uuid, 'D', 10000),
                  (2, '00000000-0000-7000-8000-000000000003'::uuid, 'C', 9700),
                  (3, '00000000-0000-7000-8000-000000000002'::uuid, 'C', 300)) AS l(n, acct, dir, amt);
COMMIT;
\echo PASS 1: balanced 3-line capture entry committed

-- 2. Unbalanced entry is rejected at COMMIT (deferred constraint trigger).
DO $$
DECLARE src_id uuid := uuidv7_derived(uuidv7_floor(now()), 'payment-2');
BEGIN
    INSERT INTO journal_entries (id, merchant_id, source_type, source_id, posting_type, occurred_at)
    VALUES (uuidv7_derived(src_id, 'capture'), '0193a1b2-0000-7000-8000-0000000000aa', 'payment', src_id, 'capture', now());
    INSERT INTO journal_lines (entry_id, line_no, account_id, merchant_id, direction, amount_minor, currency) VALUES
      (uuidv7_derived(src_id, 'capture'), 1, '00000000-0000-7000-8000-000000000001', '0193a1b2-0000-7000-8000-0000000000aa', 'D', 10000, 'INR'),
      (uuidv7_derived(src_id, 'capture'), 2, '00000000-0000-7000-8000-000000000003', '0193a1b2-0000-7000-8000-0000000000aa', 'C', 9999, 'INR');
    SET CONSTRAINTS journal_entries_balanced IMMEDIATE;   -- fire the deferred check now, inside this block
    RAISE EXCEPTION 'FAIL 2: unbalanced entry accepted';
EXCEPTION WHEN check_violation THEN
    RAISE NOTICE 'PASS 2: unbalanced entry rejected (%)', SQLERRM;
END $$;

-- 3. A replayed posting (same source + posting type) is rejected by the primary key.
DO $$
BEGIN
    INSERT INTO journal_entries (id, merchant_id, source_type, source_id, posting_type, occurred_at)
    SELECT uuidv7_derived(payment_1, 'capture'), '0193a1b2-0000-7000-8000-0000000000aa', 'payment', payment_1, 'capture', now() FROM (SELECT current_setting('test.payment_1')::uuid AS payment_1, current_setting('test.payment_old')::uuid AS payment_old) src;
    RAISE EXCEPTION 'FAIL 3: replayed posting accepted';
EXCEPTION WHEN unique_violation THEN
    RAISE NOTICE 'PASS 3: replayed posting rejected (deterministic entry id)';
END $$;

-- 4. An entry id that isn't derived from (source_id, posting_type) is rejected.
DO $$
BEGIN
    INSERT INTO journal_entries (id, merchant_id, source_type, source_id, posting_type, occurred_at)
    SELECT uuidv7_derived(uuidv7_floor(now()), 'random'), '0193a1b2-0000-7000-8000-0000000000aa', 'payment', payment_1, 'refund', now() FROM (SELECT current_setting('test.payment_1')::uuid AS payment_1, current_setting('test.payment_old')::uuid AS payment_old) src;
    RAISE EXCEPTION 'FAIL 4: non-derived entry id accepted';
EXCEPTION WHEN check_violation THEN
    RAISE NOTICE 'PASS 4: non-derived entry id rejected';
END $$;

-- 5. Append-only: the application has no UPDATE/DELETE privilege.
DO $$
BEGIN
    UPDATE journal_lines SET amount_minor = 1;
    RAISE EXCEPTION 'FAIL 5: journal line updated';
EXCEPTION WHEN insufficient_privilege THEN
    RAISE NOTICE 'PASS 5: journal is append-only for the application';
END $$;

-- 6. Balance = snapshot + lines posted after it. A late capture of an OLD payment
--    (entry id older than the snapshot time) must still be counted.
INSERT INTO balance_snapshots (account_id, as_of, balance_minor)
VALUES ('00000000-0000-7000-8000-000000000003', now() - interval '10 minutes', 50000);

BEGIN;
INSERT INTO journal_entries (id, merchant_id, source_type, source_id, posting_type, occurred_at)
SELECT uuidv7_derived(payment_old, 'capture'), '0193a1b2-0000-7000-8000-0000000000aa', 'payment', payment_old, 'capture', now() FROM (SELECT current_setting('test.payment_1')::uuid AS payment_1, current_setting('test.payment_old')::uuid AS payment_old) src;
INSERT INTO journal_lines (entry_id, line_no, account_id, merchant_id, direction, amount_minor, currency)
SELECT uuidv7_derived(payment_old, 'capture'), n, acct, '0193a1b2-0000-7000-8000-0000000000aa', dir, amt, 'INR'
FROM (SELECT current_setting('test.payment_1')::uuid AS payment_1, current_setting('test.payment_old')::uuid AS payment_old) src, (VALUES (1, '00000000-0000-7000-8000-000000000001'::uuid, 'D', 2000),
                  (2, '00000000-0000-7000-8000-000000000003'::uuid, 'C', 2000)) AS l(n, acct, dir, amt);
COMMIT;

DO $$
DECLARE bal bigint;
BEGIN
    bal := ledger_account_balance('00000000-0000-7000-8000-000000000003');
    -- 50000 (snapshot) + 9700 (capture 1) + 2000 (late capture of a 25-day-old payment)
    IF bal <> 61700 THEN RAISE EXCEPTION 'FAIL 6: merchant_pending balance = %, expected 61700', bal; END IF;
    RAISE NOTICE 'PASS 6: balance = snapshot + later postings, including a late capture of an old payment (%)', bal;
END $$;

-- 7. Line currency must match the account's currency.
DO $$
DECLARE src_id uuid := uuidv7_derived(uuidv7_floor(now()), 'payment-usd');
BEGIN
    INSERT INTO journal_entries (id, merchant_id, source_type, source_id, posting_type, occurred_at)
    VALUES (uuidv7_derived(src_id, 'capture'), '0193a1b2-0000-7000-8000-0000000000aa', 'payment', src_id, 'capture', now());
    INSERT INTO journal_lines (entry_id, line_no, account_id, merchant_id, direction, amount_minor, currency) VALUES
      (uuidv7_derived(src_id, 'capture'), 1, '00000000-0000-7000-8000-000000000001', '0193a1b2-0000-7000-8000-0000000000aa', 'D', 500, 'USD'),
      (uuidv7_derived(src_id, 'capture'), 2, '00000000-0000-7000-8000-000000000003', '0193a1b2-0000-7000-8000-0000000000aa', 'C', 500, 'USD');
    SET CONSTRAINTS journal_entries_balanced IMMEDIATE;
    RAISE EXCEPTION 'FAIL 7: USD lines posted to INR accounts';
EXCEPTION WHEN check_violation THEN
    RAISE NOTICE 'PASS 7: currency/account mismatch rejected';
END $$;

-- 8. Tenant view: merchant B sees none of A's lines; merchant A sees only its own (no platform lines).
DO $$
DECLARE a int; b int;
BEGIN
    PERFORM set_config('app.cross_tenant', '', true);
    PERFORM set_config('app.merchant_id', '0193a1b2-0000-7000-8000-0000000000bb', true);
    SELECT count(*) INTO b FROM journal_lines;
    PERFORM set_config('app.merchant_id', '0193a1b2-0000-7000-8000-0000000000aa', true);
    SELECT count(*) INTO a FROM ledger_accounts;
    IF b <> 0 OR a <> 1 THEN RAISE EXCEPTION 'FAIL 8: merchant B sees % lines; merchant A sees % accounts (expected 0 and 1)', b, a; END IF;
    RAISE NOTICE 'PASS 8: merchants see only their own ledger rows; platform accounts hidden';
END $$;
