package com.payguard.ledger.adapter.in.kafka;

import com.payguard.events.merchants.MerchantState;
import com.payguard.events.payments.PaymentCaptured;
import com.payguard.events.payments.PaymentReversed;
import com.payguard.events.payments.RefundSucceeded;
import com.payguard.ledger.application.LedgerPorts.LedgerStore;
import com.payguard.ledger.application.PostingService;
import com.payguard.ledger.application.PostingService.Kind;
import com.payguard.ledger.application.PostingService.PaymentEvent;
import java.util.List;
import java.util.Objects;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.listener.BatchListenerFailedException;
import org.springframework.kafka.support.serializer.SerializationUtils;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Inbound Kafka adapters. Payment events are consumed in batches (one DB transaction per batch,
 * ADR-0010); events the ledger doesn't post (authorisations, declines, ...) are skipped.
 */
public class LedgerKafkaListeners {

    private final PostingService postings;
    private final LedgerStore store;
    private final TransactionTemplate tx;

    public LedgerKafkaListeners(PostingService postings, LedgerStore store, TransactionTemplate tx) {
        this.postings = postings;
        this.store = store;
        this.tx = tx;
    }

    @KafkaListener(id = "ledger-payment-events", topics = "payments.payment.events.v1", groupId = "ledger-service", batch = "true")
    public void onPaymentEvents(List<ConsumerRecord<String, Object>> records) {
        for (ConsumerRecord<String, Object> r : records) {
            // ErrorHandlingDeserializer hands batch listeners a null value for undeserialisable
            // (poison) records. Never skip them silently: fail the record so the error handler
            // sends it to <topic>.dlt (ADR-0006).
            if (r.value() == null && r.headers().lastHeader(SerializationUtils.VALUE_DESERIALIZER_EXCEPTION_HEADER) != null) {
                throw new BatchListenerFailedException("Undeserialisable record", r);
            }
        }
        List<PaymentEvent> events = records.stream().map(r -> toPaymentEvent(r.value())).filter(Objects::nonNull).toList();
        if (log.isDebugEnabled()) {
            log.debug("Batch of {} record(s), {} to post; value types {}", records.size(), events.size(),
                    records.stream().map(r -> r.value() == null ? "null" : r.value().getClass().getSimpleName()).distinct().toList());
        }
        if (!events.isEmpty()) postings.apply(events);
    }

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(LedgerKafkaListeners.class);

    @KafkaListener(id = "ledger-merchant-state", topics = "merchants.merchant.state.v1", groupId = "ledger-service-merchant-state")
    public void onMerchantState(ConsumerRecord<String, Object> record) {
        if (record.value() instanceof MerchantState s) {
            tx.executeWithoutResult(status -> {
                store.systemContext();
                store.upsertMerchantStatus(s.getMerchantId(), s.getStatus().name(), s.getEnvelope().getAggregateVersion());
            });
        }
    }

    static PaymentEvent toPaymentEvent(Object value) {
        if (value instanceof PaymentCaptured e) {
            return new PaymentEvent(Kind.CAPTURED, e.getEnvelope().getMerchantId(), e.getPayment().getPaymentId(), null,
                    e.getCapturedAmountMinor(), e.getPayment().getCurrency(), e.getEnvelope().getOccurredAt());
        }
        if (value instanceof RefundSucceeded e) {
            return new PaymentEvent(Kind.REFUNDED, e.getEnvelope().getMerchantId(), e.getPayment().getPaymentId(), e.getRefundId(),
                    e.getRefundAmountMinor(), e.getPayment().getCurrency(), e.getEnvelope().getOccurredAt());
        }
        if (value instanceof PaymentReversed e) {
            return new PaymentEvent(Kind.REVERSED, e.getEnvelope().getMerchantId(), e.getPayment().getPaymentId(), null,
                    e.getReversedAmountMinor(), e.getPayment().getCurrency(), e.getEnvelope().getOccurredAt());
        }
        return null;
    }
}
