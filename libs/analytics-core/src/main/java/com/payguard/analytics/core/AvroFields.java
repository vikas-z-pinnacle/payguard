package com.payguard.analytics.core;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import org.apache.avro.generic.GenericRecord;

/**
 * Typed reads from {@link GenericRecord}s. The analytics services read events generically (by
 * field name) rather than through generated classes, so a new event type with the usual
 * envelope + payment shape is ingested without a code change. Accepts both raw Avro values
 * (Utf8, epoch micros) and logical-type conversions (UUID, Instant).
 */
public final class AvroFields {

    private AvroFields() {}

    public static boolean has(GenericRecord record, String field) {
        return record.getSchema().getField(field) != null;
    }

    public static GenericRecord record(GenericRecord record, String field) {
        Object value = value(record, field);
        if (value instanceof GenericRecord nested) return nested;
        throw new InvalidEventException("Field '" + field + "' is not a record");
    }

    /** String form of strings, enums and UUIDs; empty string when absent or null. */
    public static String string(GenericRecord record, String field) {
        Object value = has(record, field) ? record.get(field) : null;
        return value == null ? "" : value.toString();
    }

    public static UUID uuid(GenericRecord record, String field) {
        Object value = value(record, field);
        if (value instanceof UUID id) return id;
        try {
            return UUID.fromString(value.toString());
        } catch (IllegalArgumentException e) {
            throw new InvalidEventException("Field '" + field + "' is not a UUID: " + value);
        }
    }

    /** timestamp-micros as Instant. */
    public static Instant instant(GenericRecord record, String field) {
        Object value = value(record, field);
        if (value instanceof Instant instant) return instant;
        if (value instanceof Long micros) return Instant.EPOCH.plusNanos(Math.multiplyExact(micros, 1_000L));
        throw new InvalidEventException("Field '" + field + "' is not a timestamp: " + value);
    }

    public static long longValue(GenericRecord record, String field) {
        Object value = value(record, field);
        if (value instanceof Number n) return n.longValue();
        throw new InvalidEventException("Field '" + field + "' is not a number: " + value);
    }

    public static long longOrZero(GenericRecord record, String field) {
        Object value = has(record, field) ? record.get(field) : null;
        return value instanceof Number n ? n.longValue() : 0L;
    }

    public static boolean bool(GenericRecord record, String field) {
        Object value = has(record, field) ? record.get(field) : null;
        return value instanceof Boolean b && b;
    }

    /** Array of strings, or of records whose {@code subField} is the string (e.g. FraudReason.code). */
    public static List<String> strings(GenericRecord record, String field, String subField) {
        Object value = has(record, field) ? record.get(field) : null;
        List<String> out = new ArrayList<>();
        if (value instanceof Collection<?> items) {
            for (Object item : items) {
                if (item instanceof GenericRecord r && subField != null) out.add(string(r, subField));
                else if (item != null) out.add(item.toString());
            }
        }
        return out;
    }

    private static Object value(GenericRecord record, String field) {
        if (!has(record, field)) throw new InvalidEventException("Missing field '" + field + "' in " + record.getSchema().getName());
        Object value = record.get(field);
        if (value == null) throw new InvalidEventException("Null field '" + field + "' in " + record.getSchema().getName());
        return value;
    }
}
