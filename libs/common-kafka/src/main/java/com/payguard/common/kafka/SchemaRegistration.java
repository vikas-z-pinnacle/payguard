package com.payguard.common.kafka;

import com.payguard.events.audit.AuditEventRecorded;
import com.payguard.events.fraud.FraudDecisionMade;
import com.payguard.events.ledger.JournalEntryPosted;
import com.payguard.events.ledger.LedgerPostingRejected;
import com.payguard.events.merchants.MerchantState;
import com.payguard.events.merchants.WebhookEndpointState;
import com.payguard.events.notifications.WebhookDeliveryAttempted;
import com.payguard.events.payments.PaymentAuthorized;
import com.payguard.events.payments.PaymentCanceled;
import com.payguard.events.payments.PaymentCaptured;
import com.payguard.events.payments.PaymentDeclined;
import com.payguard.events.payments.PaymentFailed;
import com.payguard.events.payments.PaymentRequiresReview;
import com.payguard.events.payments.PaymentReversed;
import com.payguard.events.payments.PayoutCanceled;
import com.payguard.events.payments.PayoutFailed;
import com.payguard.events.payments.PayoutPaid;
import com.payguard.events.payments.PayoutRequested;
import com.payguard.events.payments.RefundFailed;
import com.payguard.events.payments.RefundSucceeded;
import io.confluent.kafka.schemaregistry.avro.AvroSchema;
import io.confluent.kafka.schemaregistry.client.SchemaRegistryClient;
import io.confluent.kafka.schemaregistry.client.rest.exceptions.RestClientException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.avro.Schema;

/**
 * Registers every event schema under its TopicRecordNameStrategy subject ({@code <topic>-<record full name>})
 * before a deploy (ADR-0007). Production serializers run with auto-registration off, so a schema the
 * registry rejects as incompatible (BACKWARD) fails the pipeline, not a running service.
 */
public final class SchemaRegistration {

    /** docs/05-event-catalog.md: topic → the event records published to it. */
    public static final Map<String, List<Schema>> CATALOG = catalog();

    private SchemaRegistration() {}

    private static Map<String, List<Schema>> catalog() {
        Map<String, List<Schema>> m = new LinkedHashMap<>();
        m.put("payments.payment.events.v1", List.of(PaymentAuthorized.getClassSchema(), PaymentRequiresReview.getClassSchema(),
                PaymentDeclined.getClassSchema(), PaymentFailed.getClassSchema(), PaymentCaptured.getClassSchema(),
                PaymentCanceled.getClassSchema(), PaymentReversed.getClassSchema(), RefundSucceeded.getClassSchema(),
                RefundFailed.getClassSchema()));
        m.put("payments.payout.events.v1", List.of(PayoutRequested.getClassSchema(), PayoutPaid.getClassSchema(),
                PayoutFailed.getClassSchema(), PayoutCanceled.getClassSchema()));
        m.put("ledger.posting.events.v1", List.of(JournalEntryPosted.getClassSchema(), LedgerPostingRejected.getClassSchema()));
        m.put("fraud.decision.events.v1", List.of(FraudDecisionMade.getClassSchema()));
        m.put("merchants.merchant.state.v1", List.of(MerchantState.getClassSchema()));
        m.put("merchants.webhook-endpoint.state.v1", List.of(WebhookEndpointState.getClassSchema()));
        m.put("notifications.webhook-delivery.events.v1", List.of(WebhookDeliveryAttempted.getClassSchema()));
        m.put("audit.event.events.v1", List.of(AuditEventRecorded.getClassSchema()));
        return Map.copyOf(m);
    }

    public record Registered(String subject, int id) {}

    /** @throws IllegalStateException listing every subject the registry refused (e.g. incompatible change) */
    public static List<Registered> registerAll(SchemaRegistryClient client) {
        return register(client, CATALOG);
    }

    static List<Registered> register(SchemaRegistryClient client, Map<String, List<Schema>> catalog) {
        List<Registered> done = new ArrayList<>();
        List<String> refused = new ArrayList<>();
        for (Map.Entry<String, List<Schema>> topic : catalog.entrySet()) {
            for (Schema schema : topic.getValue()) {
                String subject = topic.getKey() + "-" + schema.getFullName();
                AvroSchema avro = new AvroSchema(schema);
                try {
                    // Checked explicitly (the registry also enforces it on register) for a clear pipeline error.
                    if (client.getAllSubjects().contains(subject) && !client.testCompatibility(subject, avro)) {
                        refused.add(subject + ": incompatible with the latest registered version");
                        continue;
                    }
                    done.add(new Registered(subject, client.register(subject, avro)));
                } catch (IOException | RestClientException e) {
                    refused.add(subject + ": " + e.getMessage());
                }
            }
        }
        if (!refused.isEmpty()) throw new IllegalStateException("Schema registration refused:\n  " + String.join("\n  ", refused));
        return done;
    }

    /** {@code ./gradlew :libs:common-kafka:registerSchemas -PschemaRegistryUrl=https://...} */
    public static void main(String[] args) {
        if (args.length != 1) throw new IllegalArgumentException("usage: SchemaRegistration <schema-registry-url>");
        SchemaRegistryClient client = new io.confluent.kafka.schemaregistry.client.CachedSchemaRegistryClient(args[0], 1_000);
        for (Registered r : registerAll(client)) System.out.println("registered " + r.subject() + " id=" + r.id());
    }
}
