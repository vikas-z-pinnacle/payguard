package com.payguard.common.kafka;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.confluent.kafka.schemaregistry.avro.AvroSchema;
import io.confluent.kafka.schemaregistry.client.MockSchemaRegistryClient;
import java.util.List;
import org.apache.avro.Schema;
import org.apache.avro.SchemaBuilder;
import org.junit.jupiter.api.Test;

class SchemaRegistrationTest {

    @Test
    void registersEveryCatalogEventUnderTopicRecordNameSubjectsIdempotently() throws Exception {
        MockSchemaRegistryClient registry = new MockSchemaRegistryClient();
        List<SchemaRegistration.Registered> first = SchemaRegistration.registerAll(registry);
        assertThat(first).hasSize(20);
        assertThat(registry.getAllSubjects()).contains(
                "payments.payment.events.v1-com.payguard.events.payments.PaymentCaptured",
                "merchants.merchant.state.v1-com.payguard.events.merchants.MerchantState");
        // Re-running a deploy registers nothing new and returns the same ids.
        assertThat(SchemaRegistration.registerAll(registry)).isEqualTo(first);
    }

    @Test
    void anIncompatibleChangeFailsTheDeployStep() throws Exception {
        MockSchemaRegistryClient registry = new MockSchemaRegistryClient();
        registry.updateCompatibility(null, "BACKWARD");
        SchemaRegistration.registerAll(registry);
        // A new required field without a default breaks BACKWARD compatibility.
        Schema current = com.payguard.events.fraud.FraudDecisionMade.getClassSchema();
        Schema broken = SchemaBuilder.record(current.getName()).namespace(current.getNamespace()).fields()
                .requiredString("brand_new_required_field").endRecord();
        String subject = "fraud.decision.events.v1-" + current.getFullName();
        assertThat(registry.testCompatibility(subject, new AvroSchema(broken))).isFalse();
        assertThatThrownBy(() -> SchemaRegistration.register(registry, java.util.Map.of("fraud.decision.events.v1", List.of(broken))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining(subject + ": incompatible");
    }

    @Test
    void everyCatalogSchemaCarriesTheEnvelope() {
        SchemaRegistration.CATALOG.values().stream().flatMap(List::stream)
                .forEach(s -> assertThat(s.getField("envelope")).as(s.getFullName()).isNotNull());
    }
}
