package com.payguard.payment.adapter.in.web;

import com.payguard.common.db.ApiIds;
import com.payguard.common.web.ApiException;
import com.payguard.common.web.Caller;
import com.payguard.payment.application.ReviewService;
import com.payguard.payment.domain.Payment;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Fraud review queue for ops analysts (dashboard-v1.yaml, Reviews tag); reached through the gateway BFF. */
@RestController
@RequestMapping("/dashboard/v1/reviews")
public class ReviewsApi {

    private static final Set<String> OPS = Set.of("OPS_ANALYST", "PLATFORM_ADMIN");
    private static final int PAGE = 50;

    private final ReviewService reviews;

    public ReviewsApi(ReviewService reviews) {
        this.reviews = reviews;
    }

    public record Decision(@NotNull @Pattern(regexp = "approve|reject") String decision, @NotNull @Size(min = 5, max = 1000) String note) {}

    @GetMapping
    public Map<String, Object> list(Caller caller, @RequestParam(name = "merchant_id", required = false) String merchantId,
                                    @RequestParam(required = false) String cursor) {
        requireOps(caller);
        List<Payment> rows = reviews.queue(uuid(merchantId, "invalid_merchant_id"), uuid(cursor, "invalid_cursor"), PAGE + 1);
        boolean more = rows.size() > PAGE;
        List<Payment> page = more ? rows.subList(0, PAGE) : rows;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("data", page.stream().map(ReviewsApi::row).toList());
        out.put("next_cursor", more ? page.getLast().id().toString() : null);
        return out;
    }

    @PostMapping("/{paymentId}/decision")
    public Map<String, Object> decide(Caller caller, @PathVariable String paymentId, @Valid @RequestBody Decision body) {
        requireOps(caller);
        UUID id = ApiIds.decode(ApiIds.PAYMENT, paymentId).orElseThrow(() -> ApiException.notFound("payment_not_found", "No such payment."));
        return row(reviews.decide(id, "approve".equals(body.decision()), body.note(), caller.subject()));
    }

    /** TransactionRow (dashboard contract). */
    static Map<String, Object> row(Payment p) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("payment_id", ApiIds.encode(ApiIds.PAYMENT, p.id()));
        r.put("merchant_id", p.merchantId().toString());
        r.put("status", p.status().name().toLowerCase(Locale.ROOT));
        r.put("amount", p.details().amountMinor());
        r.put("amount_captured", p.capturedMinor());
        r.put("amount_refunded", p.refundedMinor());
        r.put("currency", p.details().currency());
        r.put("card_brand", p.details().card().brand());
        r.put("ip_country", p.details().shopper().ipCountry() == null ? "" : p.details().shopper().ipCountry());
        r.put("device_type", p.details().shopper().deviceType() == null ? "" : p.details().shopper().deviceType());
        r.put("fraud_decision", p.fraud() == null ? "" : p.fraud().decision().name().toLowerCase(Locale.ROOT));
        r.put("fraud_score", p.fraud() == null ? 0 : p.fraud().score());
        r.put("decline_code", p.declineCode());
        r.put("created_at", p.details().createdAt().toString());
        return r;
    }

    private static void requireOps(Caller caller) {
        if (!"session".equals(caller.authType()) || caller.roles().stream().noneMatch(OPS::contains)) {
            throw ApiException.forbidden("ops_only", "The review queue is for ops analysts.");
        }
    }

    private static UUID uuid(String value, String code) {
        if (value == null) return null;
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest(code, "Malformed id.");
        }
    }
}
