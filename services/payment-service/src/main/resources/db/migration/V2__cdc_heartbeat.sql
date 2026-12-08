-- CDC heartbeat (ADR-0028 §9). The Postgres server hosts several databases that share one WAL. A replication slot
-- only advances when its connector confirms a change from its own database, so a quiet database (merchants at night)
-- would make Postgres keep all WAL until the disk fills.
--
-- Debezium's heartbeat.action.query calls cdc_heartbeat() every 10 s. It writes an outbox row with an empty payload; the
-- EventRouter turns it into a tombstone on the compacted topic cdc.heartbeat.v1. The record must really be produced:
-- Kafka Connect never commits the offsets of records an SMT drops, so filtering the heartbeat would not free WAL.
-- The maintenance job's outbox partition retention removes the rows.

-- UUIDv7 (time-ordered) so the row lands in the current daily outbox partition. PostgreSQL 17 has no uuidv7().
CREATE FUNCTION cdc_heartbeat_uuidv7() RETURNS uuid
    LANGUAGE sql VOLATILE
AS $$
    SELECT encode(set_bit(set_bit(overlay(uuid_send(gen_random_uuid())
               PLACING substring(int8send((extract(epoch FROM clock_timestamp()) * 1000)::bigint) FROM 3)
               FROM 1 FOR 6), 52, 1), 53, 1), 'hex')::uuid
$$;

-- SECURITY DEFINER: the debezium role gets EXECUTE on this function only, not INSERT on the outbox.
CREATE FUNCTION cdc_heartbeat() RETURNS void
    LANGUAGE sql SECURITY DEFINER
    SET search_path = public, pg_temp
AS $$
    INSERT INTO outbox (id, aggregate_type, aggregate_id, event_type, payload)
    VALUES (cdc_heartbeat_uuidv7(), 'heartbeat', '00000000-0000-0000-0000-000000000000', 'Heartbeat', ''::bytea)
$$;

REVOKE ALL ON FUNCTION cdc_heartbeat() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION cdc_heartbeat() TO debezium;
