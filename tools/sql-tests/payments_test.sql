-- Contract tests for the payment-service schema. Run as payment_app (RLS and grants apply).
-- Each block raises an exception on failure; ON_ERROR_STOP makes psql exit non-zero.
\set ON_ERROR_STOP on
\set QUIET on

-- App roles have no TEMP privilege (least privilege), so test ids live in session settings.
SELECT set_config('test.pay_a', uuidv7_derived(uuidv7_floor(now()), 'pay-a')::text, false) AS _ \gset

-- 1. A merchant can create a payment + idempotency key in one transaction (write-ahead).
BEGIN;
SET LOCAL app.merchant_id = '0193a1b2-0000-7000-8000-0000000000aa';
INSERT INTO payments (id, merchant_id, idempotency_key, status, capture_method, amount_minor, currency,
                      pm_token, card_fingerprint, card_brand, card_bin, card_last4, card_exp_month, card_exp_year,
                      created_at, updated_at)
VALUES (current_setting('test.pay_a')::uuid, '0193a1b2-0000-7000-8000-0000000000aa', 'order-1001', 'AUTHORIZING',
        'automatic', 4999, 'INR', 'tok_vault_abc', 'fp_1', 'visa', '424242', '4242', 12, 2030, now(), now());
INSERT INTO idempotency_keys (merchant_id, idempotency_key, request_fingerprint, resource_type, resource_id)
VALUES ('0193a1b2-0000-7000-8000-0000000000aa', 'order-1001', sha256('body'::bytea), 'payment',
        current_setting('test.pay_a')::uuid);
COMMIT;
\echo PASS 1: write-ahead payment + idempotency key committed

-- 2. Same merchant + same key again => unique violation (the database guarantee behind Redis).
DO $$
BEGIN
    PERFORM set_config('app.merchant_id', '0193a1b2-0000-7000-8000-0000000000aa', true);
    INSERT INTO idempotency_keys (merchant_id, idempotency_key, request_fingerprint, resource_type, resource_id)
    VALUES ('0193a1b2-0000-7000-8000-0000000000aa', 'order-1001', sha256('body'::bytea), 'payment', gen_random_uuid());
    RAISE EXCEPTION 'FAIL 2: duplicate idempotency key was accepted';
EXCEPTION WHEN unique_violation THEN
    RAISE NOTICE 'PASS 2: duplicate idempotency key rejected';
END $$;

-- 3. Tenant isolation: merchant B sees nothing of A and cannot write rows for A.
DO $$
DECLARE n int;
BEGIN
    PERFORM set_config('app.merchant_id', '0193a1b2-0000-7000-8000-0000000000bb', true);
    SELECT count(*) INTO n FROM payments;
    IF n <> 0 THEN RAISE EXCEPTION 'FAIL 3a: merchant B sees % payments of merchant A', n; END IF;
    BEGIN
        INSERT INTO payouts (id, merchant_id, idempotency_key, amount_minor, currency, bank_account_id,
                             bank_account_last4, status, created_at, updated_at)
        VALUES (gen_random_uuid(), '0193a1b2-0000-7000-8000-0000000000aa', 'k', 100, 'INR', gen_random_uuid(),
                '1234', 'PENDING', now(), now());
        RAISE EXCEPTION 'FAIL 3b: merchant B wrote a row for merchant A';
    EXCEPTION WHEN insufficient_privilege THEN NULL;   -- RLS WITH CHECK violation
    END;
    RAISE NOTICE 'PASS 3: cross-tenant read returns nothing, cross-tenant write rejected';
END $$;

-- 4. No tenant context => no rows (fail closed).
DO $$
DECLARE n int;
BEGIN
    PERFORM set_config('app.merchant_id', '', true);
    SELECT count(*) INTO n FROM payments;
    IF n <> 0 THEN RAISE EXCEPTION 'FAIL 4: % rows visible without tenant context', n; END IF;
    RAISE NOTICE 'PASS 4: no tenant context, no rows';
END $$;

-- 5. Money invariants: refunded <= captured <= amount; captured > 0 only in captured states.
DO $$
BEGIN
    PERFORM set_config('app.merchant_id', '0193a1b2-0000-7000-8000-0000000000aa', true);
    BEGIN
        UPDATE payments SET status = 'CAPTURED', amount_captured_minor = 4999, amount_refunded_minor = 5000;
        RAISE EXCEPTION 'FAIL 5a: refund above captured accepted';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    BEGIN
        UPDATE payments SET status = 'AUTHORIZED', amount_captured_minor = 100;
        RAISE EXCEPTION 'FAIL 5b: captured amount on an AUTHORIZED payment accepted';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    RAISE NOTICE 'PASS 5: amount invariants enforced by CHECK constraints';
END $$;

-- 6. Optimistic locking pattern: a stale version updates 0 rows.
DO $$
DECLARE n int;
BEGIN
    PERFORM set_config('app.merchant_id', '0193a1b2-0000-7000-8000-0000000000aa', true);
    UPDATE payments SET status = 'CAPTURED', amount_captured_minor = 4999, version = version + 1, updated_at = now()
    WHERE id = current_setting('test.pay_a')::uuid AND version = 0;
    GET DIAGNOSTICS n = ROW_COUNT;
    IF n <> 1 THEN RAISE EXCEPTION 'FAIL 6a: first update should win'; END IF;
    UPDATE payments SET status = 'CANCELED', version = version + 1
    WHERE id = current_setting('test.pay_a')::uuid AND version = 0;
    GET DIAGNOSTICS n = ROW_COUNT;
    IF n <> 0 THEN RAISE EXCEPTION 'FAIL 6b: stale version update applied'; END IF;
    RAISE NOTICE 'PASS 6: stale optimistic-lock update affects 0 rows';
END $$;

-- 7. Lookup by id prunes to exactly one partition (UUIDv7 range partitioning).
DO $$
DECLARE plan text; scans int;
BEGIN
    PERFORM set_config('app.merchant_id', '0193a1b2-0000-7000-8000-0000000000aa', true);
    EXECUTE format('EXPLAIN (FORMAT TEXT) SELECT * FROM payments WHERE id = %L', current_setting('test.pay_a')::uuid) INTO plan;
    -- Count distinct partitions scanned ("... on payments_p202612 payments"), not index names.
    SELECT count(DISTINCT m[1]) INTO scans FROM regexp_matches(plan, ' on (payments_p\d{6})\M', 'g') AS m;
    IF scans <> 1 THEN RAISE EXCEPTION 'FAIL 7: expected 1 partition in plan, got %: %', scans, plan; END IF;
    RAISE NOTICE 'PASS 7: id lookup touches one partition (%)', substring(plan FROM 'payments_p\d{6}');
END $$;

-- 8. Money rows can't be deleted by the application; the outbox is write-only for it.
DO $$
BEGIN
    BEGIN
        DELETE FROM payments;
        RAISE EXCEPTION 'FAIL 8a: application deleted payments';
    EXCEPTION WHEN insufficient_privilege THEN NULL;
    END;
    BEGIN
        PERFORM 1 FROM outbox;
        RAISE EXCEPTION 'FAIL 8b: application can read the outbox';
    EXCEPTION WHEN insufficient_privilege THEN NULL;
    END;
    RAISE NOTICE 'PASS 8: no DELETE on payments, outbox is insert-only';
END $$;

-- 9. Outbox insert works and lands in today's daily partition.
INSERT INTO outbox (id, aggregate_type, aggregate_id, event_type, payload)
VALUES (uuidv7_derived(uuidv7_floor(now()), 'evt-1'), 'payment', current_setting('test.pay_a')::uuid, 'PaymentCaptured', '\x00'::bytea);
\echo PASS 9: outbox insert accepted

-- 10. Cross-tenant purge works through the SECURITY DEFINER function, despite RLS.
DO $$
DECLARE n int;
BEGIN
    SELECT purge_idempotency_keys(interval '0 seconds', 100) INTO n;
    IF n <> 1 THEN RAISE EXCEPTION 'FAIL 10: expected to purge 1 key, purged %', n; END IF;
    RAISE NOTICE 'PASS 10: purge_idempotency_keys removed % expired key(s)', n;
END $$;
