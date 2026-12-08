package com.payguard.payment.adapter.in.web;

import com.payguard.common.db.ApiIds;
import com.payguard.payment.domain.Payment;
import com.payguard.payment.domain.RefundAndPayout.Payout;
import com.payguard.payment.domain.RefundAndPayout.Refund;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/** Request DTOs and response views of the public API (contracts/openapi/public/payguard-v1.yaml). */
public final class ApiModels {

    private ApiModels() {}

    public record PaymentMethodDto(@NotNull @Pattern(regexp = "card") String type, @NotBlank @Size(max = 200) String token,
            @NotBlank @Size(max = 4096) String tokenMetadata) {}

    public record CustomerDto(@Email @Size(max = 254) String email, @Pattern(regexp = "^\\+[1-9][0-9]{6,14}$") String phone,
            @Size(max = 200) String name) {}

    public record BillingDto(@Pattern(regexp = "^[A-Z]{2}$") String country, @Size(max = 20) String postalCode) {}

    public record DeviceDto(@Size(max = 45) String ipAddress, @Size(max = 128) String deviceId, @Size(max = 512) String userAgent) {}

    public record CreatePaymentRequest(
            @Min(1) @Max(99_999_999_999L) long amount,
            @NotNull @Pattern(regexp = "^[A-Z]{3}$") String currency,
            @Pattern(regexp = "automatic|manual") String captureMethod,
            @NotNull @Valid PaymentMethodDto paymentMethod,
            @Valid CustomerDto customer,
            @Valid BillingDto billingAddress,
            @Valid DeviceDto device,
            @Size(max = 500) String description,
            @Size(max = 22) @Pattern(regexp = "^[A-Za-z0-9 .,*-]+$") String statementDescriptor,
            @Size(max = 20) Map<@Size(max = 40) String, @Size(max = 500) String> metadata) {}

    public record CaptureRequest(@Min(1) @Max(99_999_999_999L) Long amountToCapture) {}

    public record CancelRequest(@Pattern(regexp = "requested_by_customer|duplicate|fraudulent|abandoned") String reason) {}

    public record CreateRefundRequest(@NotBlank String paymentId, @Min(1) @Max(99_999_999_999L) Long amount,
            @Pattern(regexp = "requested_by_customer|duplicate|fraudulent|other") String reason,
            @Size(max = 20) Map<@Size(max = 40) String, @Size(max = 500) String> metadata) {}

    public record CreatePayoutRequest(@Min(1) @Max(99_999_999_999L) long amount, @NotNull @Pattern(regexp = "^[A-Z]{3}$") String currency,
            @NotBlank String bankAccountId, @Size(max = 200) String description) {}

    public static Map<String, Object> payment(Payment p, boolean livemode) {
        Payment.Details d = p.details();
        Map<String, Object> card = new LinkedHashMap<>();
        card.put("brand", d.card().brand());
        card.put("last4", d.card().last4());
        card.put("exp_month", d.card().expMonth());
        card.put("exp_year", d.card().expYear());
        card.put("country", d.card().country());
        card.put("funding", d.card().funding());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", ApiIds.encode(ApiIds.PAYMENT, p.id()));
        out.put("object", "payment");
        out.put("status", p.status().name().toLowerCase());
        out.put("amount", d.amountMinor());
        out.put("amount_captured", p.capturedMinor());
        out.put("amount_refunded", p.refundedMinor());
        out.put("currency", d.currency());
        out.put("capture_method", d.captureMethod().name().toLowerCase());
        out.put("payment_method", Map.of("type", "card", "card", card));
        if (p.fraud() != null) {
            out.put("risk", Map.of("decision", p.fraud().decision().name().toLowerCase(), "score", p.fraud().score(),
                    "reasons", p.fraud().reasons(), "unscored", p.fraud().unscored()));
        }
        out.put("decline_code", p.declineCode());
        out.put("failure_code", p.failureCode());
        out.put("cancellation_reason", p.cancelReason());
        out.put("description", d.description());
        out.put("statement_descriptor", d.statementDescriptor());
        out.put("metadata", d.metadata());
        out.put("created_at", iso(d.createdAt()));
        out.put("authorized_at", iso(p.authorizedAt()));
        out.put("captured_at", iso(p.capturedAt()));
        out.put("canceled_at", iso(p.canceledAt()));
        out.put("livemode", livemode);
        return out;
    }

    public static Map<String, Object> refund(Refund r) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", ApiIds.encode(ApiIds.REFUND, r.id()));
        out.put("object", "refund");
        out.put("payment_id", ApiIds.encode(ApiIds.PAYMENT, r.paymentId()));
        out.put("amount", r.amountMinor());
        out.put("currency", r.currency());
        out.put("status", r.status().name().toLowerCase());
        out.put("reason", r.reason());
        out.put("failure_code", r.failureCode());
        out.put("metadata", Map.of());
        out.put("created_at", iso(r.createdAt()));
        return out;
    }

    public static Map<String, Object> payout(Payout p) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", ApiIds.encode(ApiIds.PAYOUT, p.id()));
        out.put("object", "payout");
        out.put("amount", p.amountMinor());
        out.put("currency", p.currency());
        out.put("status", p.status().name().toLowerCase());
        out.put("bank_account", Map.of("id", ApiIds.encode(ApiIds.BANK_ACCOUNT, p.bankAccountId()), "last4", p.bankAccountLast4()));
        out.put("description", p.description());
        out.put("failure_code", null);
        out.put("created_at", iso(p.createdAt()));
        out.put("paid_at", null);
        return out;
    }

    private static String iso(Instant i) {
        return i == null ? null : i.toString();
    }
}
