package com.payguard.analytics.api.domain;

import java.util.Set;
import java.util.UUID;

/**
 * Whose data a request may read (ADR-0013). Resolved once per request from the gateway-asserted
 * identity; every query takes a Scope, so there is no code path without one.
 */
public sealed interface Scope {

    Set<String> OPS_ROLES = Set.of("PLATFORM_ADMIN", "OPS_ANALYST");
    Set<String> MERCHANT_ROLES = Set.of("MERCHANT_ADMIN", "MERCHANT_DEVELOPER", "MERCHANT_ANALYST");

    /** One tenant. {@code crossTenant}: an ops user looking at a merchant (audit-logged). */
    record Merchant(UUID merchantId, boolean crossTenant) implements Scope {}

    /** All tenants, platform rollups only. Ops users only. */
    record Platform() implements Scope {}

    default boolean audited() {
        return !(this instanceof Merchant m) || m.crossTenant();
    }

    /**
     * @param callerMerchant tenant in the internal JWT (all-zero for ops acting platform-wide)
     * @param roles          dashboard roles in the internal JWT
     * @param authType       only dashboard sessions may use analytics (never API keys)
     * @param requested      the optional {@code merchant_id} query parameter
     */
    static Scope resolve(UUID callerMerchant, Set<String> roles, String authType, UUID requested) {
        if (!"session".equals(authType)) {
            throw AnalyticsException.forbidden("dashboard_session_required", "Analytics is available to dashboard users only.");
        }
        if (roles.stream().anyMatch(OPS_ROLES::contains)) {
            return requested == null ? new Platform() : new Merchant(requested, true);
        }
        if (roles.stream().noneMatch(MERCHANT_ROLES::contains)) {
            throw AnalyticsException.forbidden("role_required", "Your role does not include analytics.");
        }
        if (callerMerchant == null || (callerMerchant.getMostSignificantBits() == 0 && callerMerchant.getLeastSignificantBits() == 0)) {
            throw AnalyticsException.forbidden("tenant_required", "No merchant is selected for this session.");
        }
        if (requested != null && !requested.equals(callerMerchant)) {
            throw AnalyticsException.forbidden("tenant_mismatch", "You can only view your own merchant.");
        }
        return new Merchant(callerMerchant, false);
    }
}
