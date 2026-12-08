package com.payguard.events;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.apache.avro.Schema;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Enforces the evolution rules of ADR-0007 on every schema, so FULL_TRANSITIVE
 * compatibility is designed in rather than discovered by the registry in CI.
 */
class SchemaConventionsTest {

    private static final Path AVRO_DIR = Path.of("src/main/avro");

    /** Enums that are complete by definition and will never gain symbols. */
    private static final Set<String> CLOSED_ENUMS = Set.of("com.payguard.events.ledger.Direction");

    /** Audit records reference any kind of actor/resource, including API key ids (pk_live_...) and user subjects. */
    private static final Set<String> NON_UUID_IDS = Set.of(
            "com.payguard.events.audit.AuditEventRecorded.actor_id",
            "com.payguard.events.audit.AuditEventRecorded.resource_id");

    private static final Map<String, Schema> TOP_LEVEL = new LinkedHashMap<>();
    private static final Map<String, Schema> ALL_NAMED = new LinkedHashMap<>();

    @BeforeAll
    static void parseAll() throws IOException {
        List<Path> files;
        try (Stream<Path> stream = Files.walk(AVRO_DIR)) {
            files = stream.filter(p -> p.toString().endsWith(".avsc"))
                    .sorted(Comparator
                            .comparing((Path p) -> AVRO_DIR.relativize(p).toString().replace('\\', '/').startsWith("common/") ? 0 : 1)
                            .thenComparing(p -> p.getFileName().toString().startsWith("_") ? 0 : 1)
                            .thenComparing(p -> AVRO_DIR.relativize(p).toString().replace('\\', '/')))
                    .toList();
        }
        Schema.Parser parser = new Schema.Parser();
        for (Path file : files) {
            Schema schema = parser.parse(file.toFile());
            String relative = AVRO_DIR.relativize(file).toString().replace('\\', '/');
            TOP_LEVEL.put(relative, schema);
        }
        ALL_NAMED.putAll(parser.getTypes());
    }

    @Test
    void everyEventRecordStartsWithTheEnvelope() {
        List<String> violations = new ArrayList<>();
        TOP_LEVEL.forEach((file, schema) -> {
            boolean isEvent = !file.startsWith("common/") && !file.substring(file.lastIndexOf('/') + 1).startsWith("_");
            if (!isEvent) return;
            Schema.Field first = schema.getFields().getFirst();
            if (!first.name().equals("envelope") || !first.schema().getFullName().equals("com.payguard.events.common.EventEnvelope")) {
                violations.add(file);
            }
        });
        assertThat(violations).as("event records whose first field is not the EventEnvelope").isEmpty();
    }

    @Test
    void enumsDeclareADefaultSoNewSymbolsStayCompatible() {
        List<String> violations = ALL_NAMED.values().stream()
                .filter(s -> s.getType() == Schema.Type.ENUM)
                .filter(s -> !CLOSED_ENUMS.contains(s.getFullName()))
                .filter(s -> s.getEnumDefault() == null)
                .map(Schema::getFullName)
                .toList();
        assertThat(violations).as("enums without a default symbol").isEmpty();
    }

    @Test
    void optionalFieldsAreNullFirstWithNullDefault() {
        List<String> violations = new ArrayList<>();
        forEachField((owner, field) -> {
            Schema type = field.schema();
            if (type.getType() == Schema.Type.UNION && type.getTypes().stream().anyMatch(t -> t.getType() == Schema.Type.NULL)) {
                boolean nullFirst = type.getTypes().getFirst().getType() == Schema.Type.NULL;
                boolean defaultsToNull = field.hasDefaultValue() && field.defaultVal() == org.apache.avro.JsonProperties.NULL_VALUE;
                if (!nullFirst || !defaultsToNull) violations.add(owner + "." + field.name());
            }
        });
        assertThat(violations).as("nullable fields must be [\"null\", T] with default null").isEmpty();
    }

    @Test
    void fieldNamesAreSnakeCase() {
        List<String> violations = new ArrayList<>();
        forEachField((owner, field) -> {
            if (!field.name().matches("[a-z][a-z0-9]*(_[a-z0-9]+)*")) violations.add(owner + "." + field.name());
        });
        assertThat(violations).isEmpty();
    }

    @Test
    void identifiersUseTheUuidLogicalType() {
        List<String> violations = new ArrayList<>();
        forEachField((owner, field) -> {
            boolean looksLikeId = field.name().endsWith("_id");
            if (!looksLikeId || NON_UUID_IDS.contains(owner + "." + field.name())) return;
            Schema type = field.schema().getType() == Schema.Type.UNION
                    ? field.schema().getTypes().stream().filter(t -> t.getType() != Schema.Type.NULL).findFirst().orElseThrow()
                    : field.schema();
            if (type.getLogicalType() == null || !type.getLogicalType().getName().equals("uuid")) {
                violations.add(owner + "." + field.name());
            }
        });
        assertThat(violations).as("*_id fields must use the uuid logical type").isEmpty();
    }

    @Test
    void moneyIsNeverFloatingPoint() {
        List<String> violations = new ArrayList<>();
        forEachField((owner, field) -> {
            Schema.Type type = field.schema().getType();
            boolean isAmount = field.name().contains("amount");
            if (isAmount && (type == Schema.Type.FLOAT || type == Schema.Type.DOUBLE)) violations.add(owner + "." + field.name());
        });
        assertThat(violations).isEmpty();
    }

    private static void forEachField(java.util.function.BiConsumer<String, Schema.Field> action) {
        ALL_NAMED.values().stream()
                .filter(s -> s.getType() == Schema.Type.RECORD)
                .forEach(record -> record.getFields().forEach(f -> action.accept(record.getFullName(), f)));
    }
}
