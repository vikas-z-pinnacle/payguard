package com.payguard.payment.adapter.in.web;

import com.payguard.common.db.ApiIds;
import com.payguard.common.web.ApiException;
import com.payguard.common.web.Caller;
import com.payguard.payment.adapter.in.web.ApiModels.CancelRequest;
import com.payguard.payment.adapter.in.web.ApiModels.CaptureRequest;
import com.payguard.payment.adapter.in.web.ApiModels.CreatePaymentRequest;
import com.payguard.payment.adapter.in.web.ApiModels.CreatePayoutRequest;
import com.payguard.payment.adapter.in.web.ApiModels.CreateRefundRequest;
import com.payguard.payment.application.CreatePaymentService;
import com.payguard.payment.application.CreatePaymentService.Command;
import com.payguard.payment.application.PaymentOperations;
import com.payguard.payment.application.PayoutService;
import com.payguard.payment.domain.Payment;
import com.payguard.payment.domain.PaymentTypes.CaptureMethod;
import com.payguard.payment.domain.PaymentTypes.Shopper;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Public merchant API: payments, refunds, payouts. Tenant = verified caller, never request data. */
@RestController
@Validated
public class PaymentsApi {

    private final CreatePaymentService creation;
    private final PaymentOperations operations;
    private final PayoutService payouts;
    private final RequestSecurity security;

    public PaymentsApi(CreatePaymentService creation, PaymentOperations operations, PayoutService payouts, RequestSecurity security) {
        this.creation = creation;
        this.operations = operations;
        this.payouts = payouts;
        this.security = security;
    }

    @PostMapping("/v1/payments")
    public ResponseEntity<Map<String, Object>> create(Caller caller, @RequestHeader("Idempotency-Key") String key,
            @RequestHeader(value = "X-PayGuard-Ip-Country", required = false) String ipCountry,
            @Valid @RequestBody CreatePaymentRequest r) {
        caller.requireScope("payments:write");
        validateKey(key);
        rejectCardNumbers(r.description(), r.metadata());

        var customer = r.customer();
        var device = r.device();
        Shopper shopper = new Shopper(
                customer == null ? null : security.hash(customer.email()),
                customer == null ? null : security.hash(customer.phone()),
                device == null ? null : security.hash(device.ipAddress()),
                ipCountry,
                device == null ? null : security.hash(device.deviceId()),
                device == null ? null : deviceType(device.userAgent()),
                r.billingAddress() == null ? null : r.billingAddress().country());

        CreatePaymentService.Result result = creation.create(new Command(caller.merchantId(), key,
                RequestSecurity.fingerprint("POST", "/v1/payments", r), r.amount(), r.currency(),
                "manual".equals(r.captureMethod()) ? CaptureMethod.MANUAL : CaptureMethod.AUTOMATIC,
                r.paymentMethod().token(), r.paymentMethod().tokenMetadata(), shopper, r.description(),
                r.statementDescriptor(), r.metadata()));

        return ResponseEntity.status(HttpStatus.CREATED)
                .header("Idempotent-Replayed", Boolean.toString(result.replayed()))
                .body(ApiModels.payment(result.payment(), caller.livemode()));
    }

    @GetMapping("/v1/payments/{paymentId}")
    public Map<String, Object> get(Caller caller, @PathVariable String paymentId) {
        caller.requireScope("read");
        return ApiModels.payment(operations.get(caller.merchantId(), paymentUuid(paymentId)), caller.livemode());
    }

    @GetMapping("/v1/payments")
    public Map<String, Object> list(Caller caller, @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int limit) {
        caller.requireScope("read");
        UUID before = cursor == null ? null : paymentUuid(cursor);
        List<Payment> page = operations.list(caller.merchantId(), before, limit + 1);
        boolean hasMore = page.size() > limit;
        List<Payment> data = hasMore ? page.subList(0, limit) : page;
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("object", "list");
        body.put("data", data.stream().map(p -> ApiModels.payment(p, caller.livemode())).toList());
        body.put("has_more", hasMore);
        body.put("next_cursor", hasMore ? ApiIds.encode(ApiIds.PAYMENT, data.getLast().id()) : null);
        return body;
    }

    @PostMapping("/v1/payments/{paymentId}/capture")
    public Map<String, Object> capture(Caller caller, @RequestHeader("Idempotency-Key") String key, @PathVariable String paymentId,
            @Valid @RequestBody(required = false) CaptureRequest r) {
        caller.requireScope("payments:write");
        validateKey(key);
        Long amount = r == null ? null : r.amountToCapture();
        return ApiModels.payment(operations.capture(caller.merchantId(), paymentUuid(paymentId), amount, key,
                RequestSecurity.fingerprint("POST", "/v1/payments/" + paymentId + "/capture", r)), caller.livemode());
    }

    @PostMapping("/v1/payments/{paymentId}/cancel")
    public Map<String, Object> cancel(Caller caller, @RequestHeader("Idempotency-Key") String key, @PathVariable String paymentId,
            @Valid @RequestBody(required = false) CancelRequest r) {
        caller.requireScope("payments:write");
        validateKey(key);
        return ApiModels.payment(operations.cancel(caller.merchantId(), paymentUuid(paymentId), r == null ? null : r.reason(), key,
                RequestSecurity.fingerprint("POST", "/v1/payments/" + paymentId + "/cancel", r)), caller.livemode());
    }

    @PostMapping("/v1/refunds")
    public ResponseEntity<Map<String, Object>> refund(Caller caller, @RequestHeader("Idempotency-Key") String key,
            @Valid @RequestBody CreateRefundRequest r) {
        caller.requireScope("refunds:write");
        validateKey(key);
        rejectCardNumbers(null, r.metadata());
        var refund = operations.refund(caller.merchantId(), paymentUuid(r.paymentId()), r.amount(), r.reason(), key,
                RequestSecurity.fingerprint("POST", "/v1/refunds", r));
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiModels.refund(refund));
    }

    @PostMapping("/v1/payouts")
    public ResponseEntity<Map<String, Object>> payout(Caller caller, @RequestHeader("Idempotency-Key") String key,
            @Valid @RequestBody CreatePayoutRequest r) {
        caller.requireScope("payouts:write");
        validateKey(key);
        UUID bankAccount = ApiIds.decode(ApiIds.BANK_ACCOUNT, r.bankAccountId())
                .orElseThrow(() -> ApiException.unprocessable("bank_account_invalid", "Unknown bank account."));
        var payout = payouts.create(caller.merchantId(), r.amount(), r.currency(), bankAccount, r.description(), key,
                RequestSecurity.fingerprint("POST", "/v1/payouts", r));
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiModels.payout(payout));
    }

    @GetMapping("/v1/payouts/{payoutId}")
    public Map<String, Object> getPayout(Caller caller, @PathVariable String payoutId) {
        caller.requireScope("read");
        return ApiModels.payout(payouts.get(caller.merchantId(), payoutUuid(payoutId)));
    }

    @PostMapping("/v1/payouts/{payoutId}/cancel")
    public Map<String, Object> cancelPayout(Caller caller, @RequestHeader("Idempotency-Key") String key, @PathVariable String payoutId) {
        caller.requireScope("payouts:write");
        validateKey(key);
        return ApiModels.payout(payouts.cancel(caller.merchantId(), payoutUuid(payoutId)));
    }

    private static UUID paymentUuid(String id) {
        return ApiIds.decode(ApiIds.PAYMENT, id).orElseThrow(() -> ApiException.notFound("payment_not_found", "No such payment."));
    }

    private static UUID payoutUuid(String id) {
        return ApiIds.decode(ApiIds.PAYOUT, id).orElseThrow(() -> ApiException.notFound("payout_not_found", "No such payout."));
    }

    private static void validateKey(String key) {
        if (key.isBlank() || key.length() > 255) {
            throw ApiException.badRequest("idempotency_key_invalid", "Idempotency-Key must be 1-255 characters.");
        }
    }

    private static void rejectCardNumbers(String description, Map<String, String> metadata) {
        boolean found = RequestSecurity.containsCardNumber(description)
                || (metadata != null && metadata.values().stream().anyMatch(RequestSecurity::containsCardNumber));
        if (found) {
            throw ApiException.unprocessable("card_number_detected",
                    "A field looks like a card number. Card data must only be sent to the vault.");
        }
    }

    private static String deviceType(String userAgent) {
        if (userAgent == null) return null;
        String ua = userAgent.toLowerCase();
        if (ua.contains("ipad") || ua.contains("tablet")) return "tablet";
        if (ua.contains("mobi") || ua.contains("android") || ua.contains("iphone")) return "mobile";
        return "desktop";
    }
}
