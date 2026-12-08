package com.payguard.payment.domain;

import java.time.Instant;
import java.util.UUID;

/** Refund and payout records (their state machines are small: docs/04). */
public final class RefundAndPayout {

    private RefundAndPayout() {}

    public enum RefundStatus { PENDING, SUCCEEDED, FAILED }

    public record Refund(UUID id, UUID paymentId, UUID merchantId, String idempotencyKey, long amountMinor, String currency,
            RefundStatus status, String reason, String failureCode, Instant createdAt) {

        public Refund succeeded() {
            return new Refund(id, paymentId, merchantId, idempotencyKey, amountMinor, currency, RefundStatus.SUCCEEDED, reason, null, createdAt);
        }

        public Refund failed(String code) {
            return new Refund(id, paymentId, merchantId, idempotencyKey, amountMinor, currency, RefundStatus.FAILED, reason, code, createdAt);
        }
    }

    public enum PayoutStatus { PENDING, IN_TRANSIT, PAID, FAILED, CANCELED }

    public record Payout(UUID id, UUID merchantId, String idempotencyKey, long amountMinor, String currency, UUID bankAccountId,
            String bankAccountLast4, PayoutStatus status, String description, Instant createdAt, int version) {

        public Payout canceled() {
            if (status != PayoutStatus.PENDING) {
                throw new PaymentTypes.DomainException("payout_not_cancelable", "Only pending payouts can be canceled.");
            }
            return new Payout(id, merchantId, idempotencyKey, amountMinor, currency, bankAccountId, bankAccountLast4,
                    PayoutStatus.CANCELED, description, createdAt, version);
        }
    }
}
