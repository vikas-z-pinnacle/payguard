-- Contract tests for the merchant-service schema. Run as merchant_app.
\set ON_ERROR_STOP on
\set QUIET on

SET app.cross_tenant = 'on';   -- onboarding is an ops action
INSERT INTO merchants (id, legal_name, display_name, country, default_currency, mcc)
VALUES ('0193a1b2-0000-7000-8000-0000000000aa', 'Asha Prints Pvt Ltd', 'Asha Prints', 'IN', 'INR', '5732'),
       ('0193a1b2-0000-7000-8000-0000000000bb', 'Ravi Photo LLP',      'Ravi Photo',  'IN', 'INR', '5946');
RESET app.cross_tenant;

-- 1. API key ids must match pk_<mode>_<24 alnum> and agree with the mode column.
DO $$
BEGIN
    PERFORM set_config('app.merchant_id', '0193a1b2-0000-7000-8000-0000000000aa', true);
    INSERT INTO api_keys (id, merchant_id, mode, scopes, secret_ciphertext, secret_kek_id, secret_hint, created_by)
    VALUES ('pk_live_AbCdEfGhIjKlMnOpQrStUvWx', '0193a1b2-0000-7000-8000-0000000000aa', 'live',
            ARRAY['payments:write','read'], '\x01', 'kms-key-1', 'Wx9a', 'user-1');
    BEGIN
        INSERT INTO api_keys (id, merchant_id, mode, scopes, secret_ciphertext, secret_kek_id, secret_hint, created_by)
        VALUES ('pk_test_AbCdEfGhIjKlMnOpQrStUvW1', '0193a1b2-0000-7000-8000-0000000000aa', 'live',
                ARRAY['read'], '\x01', 'kms-key-1', 'W1aa', 'user-1');
        RAISE EXCEPTION 'FAIL 1a: test key stored as live';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    BEGIN
        INSERT INTO api_keys (id, merchant_id, mode, scopes, secret_ciphertext, secret_kek_id, secret_hint, created_by)
        VALUES ('pk_live_AbCdEfGhIjKlMnOpQrStUvW2', '0193a1b2-0000-7000-8000-0000000000aa', 'live',
                ARRAY['admin:*'], '\x01', 'kms-key-1', 'W2aa', 'user-1');
        RAISE EXCEPTION 'FAIL 1b: unknown scope accepted';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
    RAISE NOTICE 'PASS 1: API key format, mode and scopes enforced';
END $$;

-- 2. Webhook URLs must be https.
DO $$
BEGIN
    PERFORM set_config('app.merchant_id', '0193a1b2-0000-7000-8000-0000000000aa', true);
    INSERT INTO webhook_endpoints (id, merchant_id, url, enabled_events, secret_ciphertext, secret_kek_id)
    VALUES (gen_random_uuid(), '0193a1b2-0000-7000-8000-0000000000aa', 'http://example.com/hook', ARRAY['*'], '\x01', 'kms-key-1');
    RAISE EXCEPTION 'FAIL 2: http webhook URL accepted';
EXCEPTION WHEN check_violation THEN
    RAISE NOTICE 'PASS 2: non-https webhook URL rejected';
END $$;

-- 3. Merchants can read only their own merchant row and keys.
DO $$
DECLARE m int; k int;
BEGIN
    PERFORM set_config('app.merchant_id', '0193a1b2-0000-7000-8000-0000000000bb', true);
    SELECT count(*) INTO m FROM merchants;
    SELECT count(*) INTO k FROM api_keys;
    IF m <> 1 OR k <> 0 THEN RAISE EXCEPTION 'FAIL 3: merchant B sees % merchants and % keys (expected 1 and 0)', m, k; END IF;
    RAISE NOTICE 'PASS 3: merchant rows and API keys are tenant-isolated';
END $$;
