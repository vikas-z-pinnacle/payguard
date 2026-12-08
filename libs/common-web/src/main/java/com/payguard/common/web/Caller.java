package com.payguard.common.web;

import java.util.Set;
import java.util.UUID;

/**
 * Who is calling, as asserted by the gateway-minted internal JWT (ADR-0013). Services never
 * read identity from plain headers. {@code merchantId} is the tenant every query is scoped to.
 */
public record Caller(String subject, UUID merchantId, Set<String> scopes, Set<String> roles, String authType, boolean livemode) {

    public static final String REQUEST_ATTRIBUTE = Caller.class.getName();

    public void requireScope(String scope) {
        if (!scopes.contains(scope)) {
            throw ApiException.forbidden("insufficient_scope", "This API key lacks the '" + scope + "' scope.");
        }
    }
}
