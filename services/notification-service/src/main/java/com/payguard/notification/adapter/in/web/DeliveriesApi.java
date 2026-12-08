package com.payguard.notification.adapter.in.web;

import com.payguard.common.db.ApiIds;
import com.payguard.common.web.ApiException;
import com.payguard.common.web.Caller;
import com.payguard.notification.application.DeliveryQueries;
import com.payguard.notification.application.NotificationPorts.DeliveryView;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Delivery log and resend (dashboard-v1.yaml, Developers tag); the gateway routes these paths here. */
@RestController
@RequestMapping("/dashboard/v1/merchant/webhook-endpoints/{endpointId}/deliveries")
public class DeliveriesApi {

    private static final Set<String> OPS = Set.of("PLATFORM_ADMIN", "OPS_ANALYST");
    private static final Set<String> MANAGERS = Set.of("MERCHANT_ADMIN", "MERCHANT_DEVELOPER");
    private static final Set<String> STATUSES = Set.of("pending", "succeeded", "failed_retrying", "exhausted");
    private static final int PAGE = 50;

    private final DeliveryQueries deliveries;

    public DeliveriesApi(DeliveryQueries deliveries) {
        this.deliveries = deliveries;
    }

    record WebhookDelivery(UUID deliveryId, String eventId, String eventType, String status, int attemptCount, Instant nextAttemptAt,
                           Integer lastHttpStatus, String lastErrorCode, Instant createdAt) {}

    record Page(List<WebhookDelivery> data, String nextCursor) {}

    @GetMapping
    public Page list(Caller caller, @RequestParam(name = "merchant_id", required = false) String merchantId, @PathVariable String endpointId,
                     @RequestParam(required = false) String status, @RequestParam(required = false) String cursor) {
        UUID merchant = merchant(caller, merchantId, false);
        if (status != null && !STATUSES.contains(status)) throw ApiException.badRequest("invalid_status", "Unknown status filter.");
        UUID before = cursor == null ? null : uuid(cursor, "invalid_cursor");
        List<DeliveryView> rows = deliveries.list(merchant, uuid(endpointId, "endpoint_not_found"), status, before, PAGE + 1)
                .orElseThrow(() -> ApiException.notFound("endpoint_not_found", "No such webhook endpoint."));
        boolean more = rows.size() > PAGE;
        List<DeliveryView> page = more ? rows.subList(0, PAGE) : rows;
        return new Page(page.stream().map(DeliveriesApi::dto).toList(), more ? page.getLast().deliveryId().toString() : null);
    }

    @PostMapping("/{deliveryId}/resend")
    public ResponseEntity<Void> resend(Caller caller, @RequestParam(name = "merchant_id", required = false) String merchantId,
                                       @PathVariable String endpointId, @PathVariable String deliveryId) {
        UUID merchant = merchant(caller, merchantId, true);
        if (!deliveries.resend(merchant, uuid(endpointId, "endpoint_not_found"), uuid(deliveryId, "delivery_not_found"))) {
            throw ApiException.notFound("delivery_not_found", "No such delivery (or it is being sent right now).");
        }
        return ResponseEntity.accepted().build();
    }

    private static WebhookDelivery dto(DeliveryView d) {
        String status = d.status().equals("IN_FLIGHT") ? "pending" : d.status().toLowerCase(Locale.ROOT);
        boolean terminal = Set.of("SUCCEEDED", "EXHAUSTED", "CANCELED").contains(d.status());
        return new WebhookDelivery(d.deliveryId(), ApiIds.encode(ApiIds.EVENT, d.eventId()), d.eventType(), status, d.attemptCount(),
                terminal ? null : d.nextAttemptAt(), d.lastHttpStatus(), d.lastErrorCode(), d.createdAt());
    }

    /** Same rules as merchant-service (ADR-0013 §5): merchants act on their own tenant, ops name it. */
    private static UUID merchant(Caller caller, String requested, boolean write) {
        if (!"session".equals(caller.authType())) throw ApiException.forbidden("dashboard_session_required", "Dashboard users only.");
        boolean ops = caller.roles().stream().anyMatch(OPS::contains);
        if (ops) {
            if (write && !caller.roles().contains("PLATFORM_ADMIN")) throw ApiException.forbidden("forbidden", "Your role does not allow this action.");
            if (requested == null) throw ApiException.badRequest("merchant_id_required", "Ops users must pass merchant_id.");
            return uuid(requested, "invalid_merchant_id");
        }
        if (caller.roles().stream().noneMatch(MANAGERS::contains)) throw ApiException.forbidden("forbidden", "Your role does not allow this action.");
        if (requested != null && !requested.equals(caller.merchantId().toString())) {
            throw ApiException.forbidden("tenant_mismatch", "You can only view your own merchant.");
        }
        return caller.merchantId();
    }

    private static UUID uuid(String value, String code) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            throw code.endsWith("_not_found") ? ApiException.notFound(code, "Not found.") : ApiException.badRequest(code, "Malformed id.");
        }
    }
}
