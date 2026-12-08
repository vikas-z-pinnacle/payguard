package com.payguard.common.kafka;

import java.nio.ByteBuffer;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.avro.LogicalType;
import org.apache.avro.Schema;
import org.apache.avro.generic.GenericData;
import org.apache.avro.specific.SpecificData;
import org.apache.avro.specific.SpecificRecord;

/**
 * Builds a valid instance of a generated event class for a schema, with placeholder values. Used to warm the
 * serializer's schema-id cache: serializing the sample takes exactly the path a real event of that type takes.
 * Samples are never written anywhere.
 */
final class AvroSamples {

    private AvroSamples() {}

    static SpecificRecord of(Schema schema) {
        return (SpecificRecord) value(schema);
    }

    private static Object value(Schema schema) {
        LogicalType logical = schema.getLogicalType();
        if (logical != null) {
            switch (logical.getName()) {
                case "uuid":
                    return new UUID(0, 0);
                case "timestamp-micros":
                case "timestamp-millis":
                    return Instant.EPOCH;
                default:
                    throw new IllegalArgumentException("No sample for logical type " + logical.getName());
            }
        }
        return switch (schema.getType()) {
            case RECORD -> {
                SpecificRecord record = (SpecificRecord) SpecificData.get().newRecord(null, schema);
                for (Schema.Field field : schema.getFields()) {
                    record.put(field.pos(), value(field.schema()));
                }
                yield record;
            }
            case UNION -> value(schema.getTypes().stream()
                    .filter(s -> s.getType() == Schema.Type.NULL).findFirst()
                    .orElse(schema.getTypes().get(0)));
            case ENUM -> SpecificData.get().createEnum(schema.getEnumSymbols().get(0), schema);
            case ARRAY -> List.of();
            case MAP -> Map.of();
            case STRING -> "sample";
            case BYTES -> ByteBuffer.allocate(0);
            case FIXED -> new GenericData.Fixed(schema, new byte[schema.getFixedSize()]);
            case INT -> 0;
            case LONG -> 0L;
            case FLOAT -> 0f;
            case DOUBLE -> 0d;
            case BOOLEAN -> false;
            case NULL -> null;
        };
    }
}
