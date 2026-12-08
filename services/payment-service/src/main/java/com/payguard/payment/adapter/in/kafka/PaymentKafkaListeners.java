package com.payguard.payment.adapter.in.kafka;

import com.payguard.events.ledger.LedgerPostingRejected;
import com.payguard.events.merchants.MerchantState;
import com.payguard.payment.application.PaymentOperations;
import com.payguard.payment.domain.PaymentTypes.FallbackMode;
import com.payguard.payment.domain.PaymentTypes.MerchantConfig;
import com.payguard.payment.domain.PaymentTypes.MerchantStatus;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;

/** Inbound events: ledger rejections (compensation, ADR-0003) and the merchant config projection. */
public class PaymentKafkaListeners {

    private final PaymentOperations operations;

    public PaymentKafkaListeners(PaymentOperations operations) {
        this.operations = operations;
    }

    @KafkaListener(id = "payment-ledger-rejections", topics = "ledger.posting.events.v1", groupId = "payment-service-ledger")
    public void onLedgerEvent(ConsumerRecord<String, Object> record) {
        LedgerRejection rejection = toRejection(record.value());
        if (rejection != null) operations.compensateLedgerRejection(rejection.paymentId(), rejection.reasonCode());
    }

    @KafkaListener(id = "payment-merchant-state", topics = "merchants.merchant.state.v1", groupId = "payment-service-merchant-state")
    public void onMerchantState(ConsumerRecord<String, Object> record) {
        if (record.value() instanceof MerchantState s && s.getStatus() != com.payguard.events.merchants.MerchantStatus.UNKNOWN) {
            var policy = s.getFraudPolicy();
            FallbackMode mode = switch (policy.getFallbackMode()) {
                case ALLOW_ALL -> FallbackMode.ALLOW_ALL;
                case DECLINE_ALL -> FallbackMode.DECLINE_ALL;
                default -> FallbackMode.THRESHOLD;
            };
            operations.upsertMerchantConfig(new MerchantConfig(s.getMerchantId(), MerchantStatus.valueOf(s.getStatus().name()),
                    s.getDefaultCurrency(), mode, policy.getFallbackThresholdMinor(), policy.getReviewScore(), policy.getDeclineScore(),
                    s.getPayoutsEnabled()), s.getEnvelope().getAggregateVersion());
        }
    }

    public record LedgerRejection(java.util.UUID paymentId, String reasonCode) {}

    /** Only payment capture rejections are compensated; JournalEntryPosted and other sources are ignored. */
    public static LedgerRejection toRejection(Object value) {
        if (value instanceof LedgerPostingRejected r && "payment".equals(r.getSourceType())) {
            return new LedgerRejection(r.getSourceId(), r.getReasonCode());
        }
        return null;
    }
}
