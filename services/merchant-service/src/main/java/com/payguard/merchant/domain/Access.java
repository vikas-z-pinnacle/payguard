package com.payguard.merchant.domain;

import com.payguard.merchant.domain.MerchantTypes.DomainException;
import java.util.Set;
import java.util.UUID;

/**
 * Who may do what to which merchant (ADR-0013 §5). Built from the gateway-asserted identity.
 * Merchant users act on their own merchant only; ops act on the merchant named in the request.
 */
public record Access(String actor, UUID merchantId, Set<String> roles, boolean ops) {

    public static final Set<String> OPS_ROLES = Set.of("PLATFORM_ADMIN", "OPS_ANALYST");

    public enum Permission {
        READ_SETTINGS, WRITE_SETTINGS, READ_KEYS, MANAGE_TEST_KEYS, MANAGE_LIVE_KEYS, MANAGE_WEBHOOKS, MANAGE_BANK_ACCOUNTS, PLATFORM_ADMIN
    }

    /**
     * @param callerMerchant tenant from the internal JWT (all-zero for ops)
     * @param requested      optional merchant_id in the request
     */
    public static Access resolve(String actor, UUID callerMerchant, Set<String> roles, String authType, UUID requested) {
        if (!"session".equals(authType)) throw new DomainException("dashboard_session_required", "Use the dashboard to manage merchant settings.");
        boolean ops = roles.stream().anyMatch(OPS_ROLES::contains);
        if (ops) {
            if (requested == null) throw new DomainException("merchant_id_required", "Ops users must pass merchant_id.");
            return new Access(actor, requested, roles, true);
        }
        if (callerMerchant == null || (callerMerchant.getMostSignificantBits() == 0 && callerMerchant.getLeastSignificantBits() == 0)) {
            throw new DomainException("tenant_required", "No merchant is selected for this session.");
        }
        if (requested != null && !requested.equals(callerMerchant)) {
            throw new DomainException("tenant_mismatch", "You can only manage your own merchant.");
        }
        return new Access(actor, callerMerchant, roles, false);
    }

    public void require(Permission permission) {
        if (!allows(permission)) throw new DomainException("forbidden", "Your role does not allow this action.");
    }

    public boolean allows(Permission p) {
        boolean admin = roles.contains("MERCHANT_ADMIN");
        boolean developer = roles.contains("MERCHANT_DEVELOPER");
        boolean platformAdmin = roles.contains("PLATFORM_ADMIN");
        return switch (p) {
            case READ_SETTINGS -> ops || admin || developer || roles.contains("MERCHANT_ANALYST");
            case READ_KEYS -> ops || admin || developer;
            case WRITE_SETTINGS, MANAGE_LIVE_KEYS, MANAGE_BANK_ACCOUNTS -> admin || platformAdmin;
            case MANAGE_TEST_KEYS, MANAGE_WEBHOOKS -> admin || developer || platformAdmin;
            case PLATFORM_ADMIN -> platformAdmin;
        };
    }
}
