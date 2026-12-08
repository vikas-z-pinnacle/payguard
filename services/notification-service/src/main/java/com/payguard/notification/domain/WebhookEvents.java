package com.payguard.notification.domain;

import com.payguard.common.db.ApiIds;
import com.payguard.events.common.EventEnvelope;
import com.payguard.events.payments.PaymentAuthorized;
import com.payguard.events.payments.PaymentCanceled;
import com.payguard.events.payments.PaymentCaptured;
import com.payguard.events.payments.PaymentDeclined;
import com.payguard.events.payments.PaymentDetails;
import com.payguard.events.payments.PaymentFailed;
import com.payguard.events.payments.PaymentRequiresReview;
import com.payguard.events.payments.PaymentReversed;
import com.payguard.events.payments.PayoutCanceled;
import com.payguard.events.payments.PayoutDetails;
import com.payguard.events.payments.PayoutFailed;
import com.payguard.events.payments.PayoutPaid;
import com.payguard.events.payments.PayoutRequested;
import com.payguard.events.payments.RefundFailed;
import com.payguard.events.payments.RefundSucceeded;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Renders internal Avro events as the public webhook {@code Event} (contracts/openapi/public,
 * {@code webhooks.event}). The data objects mirror the REST resources, so merchants parse one
 * shape. {@code id} is the source event id (evt_...): merchants deduplicate on it.
 */
public final class WebhookEvents {

    public static final String API_VERSION = "v1";

    private WebhookEvents() {}

    /** A renderable event: what is stored once and delivered to N endpoints. */
    public record WebhookEvent(UUID eventId, UUID merchantId, String type, Map<String, Object> body, Instant createdAt) {}

    /** Empty for events merchants don't receive. */
    public static Optional<WebhookEvent> render(Object event, boolean livemode) {
        return switch (event) {
            case PaymentAuthorized e -> payment(e.getEnvelope(), "payment.authorized", e.getPayment(), livemode, e.getAuthorizedAt(), null, null, null);
            case PaymentRequiresReview e -> payment(e.getEnvelope(), "payment.requires_review", e.getPayment(), livemode, null, null, null, null);
            case PaymentDeclined e -> payment(e.getEnvelope(), "payment.declined", e.getPayment(), livemode, null, null, null, e.getDeclineCode());
            case PaymentFailed e -> payment(e.getEnvelope(), "payment.failed", e.getPayment(), livemode, null, null, e.getFailureCode(), null);
            case PaymentCaptured e -> payment(e.getEnvelope(), "payment.captured", e.getPayment(), livemode, null, e.getCapturedAt(), null, null);
            case PaymentCanceled e -> payment(e.getEnvelope(), "payment.canceled", e.getPayment(), livemode, null, null, null, null)
                    .map(w -> withPaymentField(w, "cancellation_reason", e.getReason(), "canceled_at", e.getEnvelope().getOccurredAt().toString()));
            case PaymentReversed e -> payment(e.getEnvelope(), "payment.reversed", e.getPayment(), livemode, null, null, null, null);
            case RefundSucceeded e -> refund(e.getEnvelope(), "refund.succeeded", e.getPayment(), e.getRefundId(), e.getRefundAmountMinor(),
                    "succeeded", e.getReason(), null, livemode);
            case RefundFailed e -> refund(e.getEnvelope(), "refund.failed", e.getPayment(), e.getRefundId(), e.getRefundAmountMinor(),
                    "failed", null, e.getFailureCode(), livemode);
            case PayoutRequested e -> payout(e.getEnvelope(), "payout.pending", e.getPayout(), null, null, livemode);
            case PayoutPaid e -> payout(e.getEnvelope(), "payout.paid", e.getPayout(), e.getPaidAt(), null, livemode);
            case PayoutFailed e -> payout(e.getEnvelope(), "payout.failed", e.getPayout(), null, e.getFailureCode(), livemode);
            case PayoutCanceled e -> payout(e.getEnvelope(), "payout.canceled", e.getPayout(), null, null, livemode);
            default -> Optional.empty();
        };
    }

    private static Optional<WebhookEvent> payment(EventEnvelope env, String type, PaymentDetails p, boolean livemode, Instant authorizedAt,
                                                  Instant capturedAt, String failureCode, String declineCode) {
        Map<String, Object> card = new LinkedHashMap<>();
        card.put("brand", p.getCard().getBrand());
        card.put("last4", p.getCard().getLast4());
        card.put("exp_month", p.getCard().getExpMonth());
        card.put("exp_year", p.getCard().getExpYear());
        card.put("country", p.getCard().getCountry());
        card.put("funding", p.getCard().getFunding());

        Map<String, Object> risk = new LinkedHashMap<>();
        risk.put("decision", lower(p.getFraud().getDecision().name()));
        risk.put("score", p.getFraud().getScore());
        risk.put("reasons", p.getFraud().getReasons());
        risk.put("unscored", p.getFraud().getUnscored());

        Map<String, Object> o = new LinkedHashMap<>();
        o.put("id", ApiIds.encode(ApiIds.PAYMENT, p.getPaymentId()));
        o.put("object", "payment");
        o.put("status", lower(p.getStatus().name()));
        o.put("amount", p.getAmountMinor());
        o.put("amount_captured", p.getAmountCapturedMinor());
        o.put("amount_refunded", p.getAmountRefundedMinor());
        o.put("currency", p.getCurrency());
        o.put("capture_method", lower(p.getCaptureMethod().name()));
        o.put("payment_method", Map.of("type", "card", "card", card));
        o.put("risk", risk);
        o.put("decline_code", declineCode != null ? declineCode : p.getDeclineCode());
        o.put("failure_code", failureCode);
        o.put("cancellation_reason", null);
        o.put("description", null);
        o.put("statement_descriptor", null);
        o.put("metadata", p.getMetadata());
        o.put("created_at", p.getCreatedAt().toString());
        o.put("authorized_at", authorizedAt == null ? null : authorizedAt.toString());
        o.put("captured_at", capturedAt == null ? null : capturedAt.toString());
        o.put("canceled_at", null);
        o.put("livemode", livemode);
        return Optional.of(event(env, type, o, livemode));
    }

    private static Optional<WebhookEvent> refund(EventEnvelope env, String type, PaymentDetails p, UUID refundId, long amount, String status,
                                                 String reason, String failureCode, boolean livemode) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("id", ApiIds.encode(ApiIds.REFUND, refundId));
        o.put("object", "refund");
        o.put("payment_id", ApiIds.encode(ApiIds.PAYMENT, p.getPaymentId()));
        o.put("amount", amount);
        o.put("currency", p.getCurrency());
        o.put("status", status);
        o.put("reason", reason);
        o.put("failure_code", failureCode);
        o.put("metadata", Map.of());
        o.put("created_at", env.getOccurredAt().toString());
        return Optional.of(event(env, type, o, livemode));
    }

    private static Optional<WebhookEvent> payout(EventEnvelope env, String type, PayoutDetails p, Instant paidAt, String failureCode,
                                                 boolean livemode) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("id", ApiIds.encode(ApiIds.PAYOUT, p.getPayoutId()));
        o.put("object", "payout");
        o.put("amount", p.getAmount().getAmountMinor());
        o.put("currency", p.getAmount().getCurrency());
        o.put("status", lower(p.getStatus().name()));
        o.put("bank_account", Map.of("id", ApiIds.encode(ApiIds.BANK_ACCOUNT, p.getBankAccountId()), "last4", p.getBankAccountLast4()));
        o.put("description", null);
        o.put("failure_code", failureCode);
        o.put("created_at", p.getCreatedAt().toString());
        o.put("paid_at", paidAt == null ? null : paidAt.toString());
        return Optional.of(event(env, type, o, livemode));
    }

    private static WebhookEvent event(EventEnvelope env, String type, Map<String, Object> object, boolean livemode) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", ApiIds.encode(ApiIds.EVENT, env.getEventId()));
        body.put("object", "event");
        body.put("type", type);
        body.put("api_version", API_VERSION);
        body.put("created_at", env.getOccurredAt().toString());
        body.put("livemode", livemode);
        body.put("data", Map.of("object", object));
        return new WebhookEvent(env.getEventId(), env.getMerchantId(), type, body, env.getOccurredAt());
    }

    @SuppressWarnings("unchecked")
    private static WebhookEvent withPaymentField(WebhookEvent w, String k1, Object v1, String k2, Object v2) {
        Map<String, Object> object = new LinkedHashMap<>((Map<String, Object>) ((Map<String, Object>) w.body().get("data")).get("object"));
        object.put(k1, v1);
        object.put(k2, v2);
        Map<String, Object> body = new LinkedHashMap<>(w.body());
        body.put("data", Map.of("object", object));
        return new WebhookEvent(w.eventId(), w.merchantId(), w.type(), body, w.createdAt());
    }

    private static String lower(String s) {
        return s.toLowerCase(Locale.ROOT);
    }

    /** '*' or an exact type. */
    public static boolean subscribed(java.util.List<String> enabledEvents, String type) {
        return enabledEvents.contains("*") || enabledEvents.contains(type);
    }
}
