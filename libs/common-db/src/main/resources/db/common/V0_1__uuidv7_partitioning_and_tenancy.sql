-- =============================================================================
-- Shared by every PayGuard service database (Flyway location classpath:db/common).
-- 1. UUIDv7 helpers: time-ordered ids let us range-partition BY ID, so the primary
--    key is just (id) and a lookup by id touches exactly one partition (ADR-0022).
-- 2. Partition management: create ahead, drop behind.
-- 3. Tenant context for row-level security (ADR-0013).
-- =============================================================================

-- Smallest UUID whose embedded UUIDv7 timestamp is >= ts. Used as partition bounds.
CREATE FUNCTION uuidv7_floor(ts timestamptz) RETURNS uuid
LANGUAGE sql IMMUTABLE PARALLEL SAFE STRICT AS $$
    SELECT (lpad(to_hex(floor(extract(epoch FROM ts) * 1000)::bigint), 12, '0')
            || '00000000000000000000')::uuid
$$;

-- The creation time embedded in a UUIDv7 (millisecond precision).
CREATE FUNCTION uuidv7_timestamp(id uuid) RETURNS timestamptz
LANGUAGE sql IMMUTABLE PARALLEL SAFE STRICT AS $$
    SELECT to_timestamp(('x' || substr(replace(id::text, '-', ''), 1, 12))::bit(48)::bigint / 1000.0)
$$;

-- Deterministic UUIDv7: timestamp taken from time_source (itself a UUIDv7), random
-- bits replaced by a hash of (time_source, discriminator). The same inputs always give
-- the same id, so replaying an event can't create a second row (ADR-0022).
-- Java implementation: libs/common-db UuidV7.derived(); both must stay byte-identical.
CREATE FUNCTION uuidv7_derived(time_source uuid, discriminator text) RETURNS uuid
LANGUAGE sql IMMUTABLE PARALLEL SAFE STRICT AS $$
    SELECT (substr(replace(time_source::text, '-', ''), 1, 12)          -- 48-bit timestamp
            || '7'                                                     -- version 7
            || substr(h, 1, 3)                                         -- 12 bits of hash
            || substr('89ab', (('x' || substr(h, 4, 1))::bit(4)::int % 4) + 1, 1)  -- RFC 4122 variant
            || substr(h, 5, 15))::uuid                                 -- 60 bits of hash
    FROM (SELECT md5(time_source::text || ':' || discriminator) AS h) AS hashed
$$;

-- Create monthly partitions [first_month, first_month + months) of a table
-- partitioned BY RANGE (uuid id). Idempotent: existing partitions are skipped.
CREATE FUNCTION create_monthly_uuidv7_partitions(parent regclass, first_month date, months int)
RETURNS int LANGUAGE plpgsql AS $$
DECLARE
    v_schema  text;
    v_table   text;
    v_month   date;
    v_name    text;
    v_created int := 0;
BEGIN
    SELECT n.nspname, c.relname INTO v_schema, v_table
    FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
    WHERE c.oid = parent;

    FOR i IN 0 .. months - 1 LOOP
        v_month := (date_trunc('month', first_month) + make_interval(months => i))::date;
        v_name  := v_table || '_p' || to_char(v_month, 'YYYYMM');
        IF to_regclass(format('%I.%I', v_schema, v_name)) IS NULL THEN
            EXECUTE format(
                'CREATE TABLE %I.%I PARTITION OF %I.%I FOR VALUES FROM (%L) TO (%L)',
                v_schema, v_name, v_schema, v_table,
                uuidv7_floor(v_month::timestamp AT TIME ZONE 'UTC'),
                uuidv7_floor((v_month + interval '1 month')::timestamp AT TIME ZONE 'UTC'));
            v_created := v_created + 1;
        END IF;
    END LOOP;
    RETURN v_created;
END;
$$;

-- Same for daily partitions (outbox, webhook deliveries).
CREATE FUNCTION create_daily_uuidv7_partitions(parent regclass, first_day date, days int)
RETURNS int LANGUAGE plpgsql AS $$
DECLARE
    v_schema  text;
    v_table   text;
    v_day     date;
    v_name    text;
    v_created int := 0;
BEGIN
    SELECT n.nspname, c.relname INTO v_schema, v_table
    FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
    WHERE c.oid = parent;

    FOR i IN 0 .. days - 1 LOOP
        v_day  := first_day + i;
        v_name := v_table || '_p' || to_char(v_day, 'YYYYMMDD');
        IF to_regclass(format('%I.%I', v_schema, v_name)) IS NULL THEN
            EXECUTE format(
                'CREATE TABLE %I.%I PARTITION OF %I.%I FOR VALUES FROM (%L) TO (%L)',
                v_schema, v_name, v_schema, v_table,
                uuidv7_floor(v_day::timestamp AT TIME ZONE 'UTC'),
                uuidv7_floor((v_day + 1)::timestamp AT TIME ZONE 'UTC'));
            v_created := v_created + 1;
        END IF;
    END LOOP;
    RETURN v_created;
END;
$$;

-- Drop partitions whose whole range is older than cutoff (retention / after archiving).
-- Returns the names dropped. Archiving (export to object storage) must happen first.
CREATE FUNCTION drop_uuidv7_partitions_before(parent regclass, cutoff timestamptz)
RETURNS SETOF text LANGUAGE plpgsql AS $$
DECLARE
    r record;
    v_upper uuid;
BEGIN
    FOR r IN
        SELECT c.oid::regclass AS part, pg_get_expr(c.relpartbound, c.oid) AS bound
        FROM pg_inherits i JOIN pg_class c ON c.oid = i.inhrelid
        WHERE i.inhparent = parent
    LOOP
        v_upper := substring(r.bound FROM 'TO \(''([0-9a-f-]{36})''\)')::uuid;
        IF v_upper IS NOT NULL AND uuidv7_timestamp(v_upper) <= cutoff THEN
            EXECUTE format('ALTER TABLE %s DETACH PARTITION %s', parent, r.part);
            EXECUTE format('DROP TABLE %s', r.part);
            RETURN NEXT r.part::text;
        END IF;
    END LOOP;
END;
$$;

-- -----------------------------------------------------------------------------
-- Tenant context for row-level security. The application runs, per transaction:
--   SET LOCAL app.merchant_id = '<uuid>';           -- normal tenant-scoped work
--   SET LOCAL app.cross_tenant = 'on';              -- jobs and audited ops reads only
-- Unset context => no rows (fail closed).
-- -----------------------------------------------------------------------------
CREATE FUNCTION app_current_merchant() RETURNS uuid
LANGUAGE sql STABLE PARALLEL SAFE AS $$
    SELECT nullif(current_setting('app.merchant_id', true), '')::uuid
$$;

CREATE FUNCTION app_cross_tenant() RETURNS boolean
LANGUAGE sql STABLE PARALLEL SAFE AS $$
    SELECT coalesce(current_setting('app.cross_tenant', true), '') = 'on'
$$;
