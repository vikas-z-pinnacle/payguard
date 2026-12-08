-- Contract tests for the notification-service schema. Run as notification_app.
\set ON_ERROR_STOP on
\set QUIET on

SET app.cross_tenant = 'on';   -- the delivery scheduler is system work

-- App roles have no TEMP privilege; the test event id lives in a session setting and
-- `t` below is an inline subquery over it.
SELECT set_config('test.event_id', uuidv7_derived(uuidv7_floor(now()), 'event-1')::text, false) AS _ \gset

INSERT INTO webhook_events (event_id, merchant_id, event_type, api_version, payload)
SELECT event_id, merchant_id, 'payment.captured', 'v1', '{"id":"evt_x"}' FROM (SELECT current_setting('test.event_id')::uuid AS event_id, '0193a1b2-0000-7000-8000-00000000e001'::uuid AS endpoint_id, '0193a1b2-0000-7000-8000-0000000000aa'::uuid AS merchant_id) t;

-- 1. Delivery id is derived from (event, endpoint): scheduling the same pair twice is a no-op.
DO $$
DECLARE n int;
BEGIN
    INSERT INTO webhook_deliveries (id, event_id, endpoint_id, merchant_id)
    SELECT uuidv7_derived(event_id, endpoint_id::text), event_id, endpoint_id, merchant_id FROM (SELECT current_setting('test.event_id')::uuid AS event_id, '0193a1b2-0000-7000-8000-00000000e001'::uuid AS endpoint_id, '0193a1b2-0000-7000-8000-0000000000aa'::uuid AS merchant_id) t
    ON CONFLICT (id) DO NOTHING;
    INSERT INTO webhook_deliveries (id, event_id, endpoint_id, merchant_id)
    SELECT uuidv7_derived(event_id, endpoint_id::text), event_id, endpoint_id, merchant_id FROM (SELECT current_setting('test.event_id')::uuid AS event_id, '0193a1b2-0000-7000-8000-00000000e001'::uuid AS endpoint_id, '0193a1b2-0000-7000-8000-0000000000aa'::uuid AS merchant_id) t
    ON CONFLICT (id) DO NOTHING;
    SELECT count(*) INTO n FROM webhook_deliveries;
    IF n <> 1 THEN RAISE EXCEPTION 'FAIL 1: % deliveries scheduled for one (event, endpoint)', n; END IF;
    RAISE NOTICE 'PASS 1: re-consumed event schedules no duplicate delivery';
END $$;

-- 2. The scheduler's claim query works on the partitioned table (FOR UPDATE SKIP LOCKED).
DO $$
DECLARE claimed int;
BEGIN
    WITH due AS (
        SELECT id FROM webhook_deliveries
        WHERE status IN ('PENDING', 'FAILED_RETRYING') AND next_attempt_at <= now()
        ORDER BY next_attempt_at
        LIMIT 500
        FOR UPDATE SKIP LOCKED
    )
    UPDATE webhook_deliveries d
    SET status = 'IN_FLIGHT', lease_expires_at = now() + interval '30 seconds', updated_at = now()
    FROM due WHERE d.id = due.id;
    GET DIAGNOSTICS claimed = ROW_COUNT;
    IF claimed <> 1 THEN RAISE EXCEPTION 'FAIL 2: claimed % deliveries, expected 1', claimed; END IF;
    RAISE NOTICE 'PASS 2: due deliveries claimed with SKIP LOCKED';
END $$;

-- 3. IN_FLIGHT requires a lease (so crashed workers' deliveries can be recovered).
DO $$
BEGIN
    UPDATE webhook_deliveries SET lease_expires_at = NULL;
    RAISE EXCEPTION 'FAIL 3: IN_FLIGHT without lease accepted';
EXCEPTION WHEN check_violation THEN
    RAISE NOTICE 'PASS 3: IN_FLIGHT delivery must carry a lease';
END $$;

-- 4. Merchants only see their own delivery log.
DO $$
DECLARE n int;
BEGIN
    PERFORM set_config('app.cross_tenant', '', true);
    PERFORM set_config('app.merchant_id', '0193a1b2-0000-7000-8000-0000000000bb', true);
    SELECT count(*) INTO n FROM webhook_deliveries;
    IF n <> 0 THEN RAISE EXCEPTION 'FAIL 4: other merchant sees % deliveries', n; END IF;
    RAISE NOTICE 'PASS 4: delivery log is tenant-isolated';
END $$;
