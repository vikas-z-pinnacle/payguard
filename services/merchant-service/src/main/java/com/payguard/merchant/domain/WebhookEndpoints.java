package com.payguard.merchant.domain;

import com.payguard.merchant.domain.MerchantTypes.DomainException;
import java.net.IDN;
import java.net.URI;
import java.net.URISyntaxException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Merchant webhook endpoints. URL checks here are syntactic (https, no credentials, no literal
 * private address or internal host name). The authoritative SSRF check happens again at connect
 * time in notification-service, against the resolved IP (DNS can change after registration).
 */
public final class WebhookEndpoints {

    public static final Set<String> EVENT_TYPES = Set.of("payment.authorized", "payment.requires_review", "payment.declined",
            "payment.failed", "payment.captured", "payment.canceled", "payment.reversed", "refund.succeeded", "refund.failed",
            "payout.pending", "payout.paid", "payout.failed", "payout.canceled");
    public static final Duration MAX_ROTATION_OVERLAP = Duration.ofHours(168);
    private static final Pattern IPV4 = Pattern.compile("^\\d{1,3}(\\.\\d{1,3}){3}$");
    private static final Set<String> INTERNAL_SUFFIXES = Set.of(".local", ".internal", ".localhost", ".svc", ".cluster.local", ".lan");

    private WebhookEndpoints() {}

    public enum Status { ENABLED, DISABLED, DISABLED_FAILING, DELETED }

    public record WebhookEndpoint(UUID id, UUID merchantId, String url, String description, List<String> enabledEvents, Status status,
                                  int secretVersion, Instant previousSecretExpiresAt, Instant createdAt, Instant updatedAt, int version) {

        public WebhookEndpoint update(String newUrl, List<String> newEvents, Status newStatus, String newDescription, Instant now) {
            requireNotDeleted();
            if (newStatus == Status.DELETED || newStatus == Status.DISABLED_FAILING) {
                throw new DomainException("invalid_status", "status must be enabled or disabled.");
            }
            return new WebhookEndpoint(id, merchantId, newUrl == null ? url : validateUrl(newUrl),
                    newDescription == null ? description : validateDescription(newDescription),
                    newEvents == null ? enabledEvents : validateEvents(newEvents), newStatus == null ? status : newStatus,
                    secretVersion, previousSecretExpiresAt, createdAt, now, version);
        }

        public WebhookEndpoint rotated(Duration overlap, Instant now) {
            requireNotDeleted();
            if (overlap.isNegative() || overlap.compareTo(MAX_ROTATION_OVERLAP) > 0) {
                throw new DomainException("invalid_overlap", "overlap_hours must be 0..168.");
            }
            return new WebhookEndpoint(id, merchantId, url, description, enabledEvents, status, secretVersion + 1,
                    overlap.isZero() ? null : now.plus(overlap), createdAt, now, version);
        }

        public WebhookEndpoint deleted(Instant now) {
            requireNotDeleted();
            return new WebhookEndpoint(id, merchantId, url, description, enabledEvents, Status.DELETED, secretVersion,
                    previousSecretExpiresAt, createdAt, now, version);
        }

        private void requireNotDeleted() {
            if (status == Status.DELETED) throw new DomainException("endpoint_not_found", "No such webhook endpoint.");
        }
    }

    public static WebhookEndpoint create(UUID id, UUID merchantId, String url, List<String> events, String description, Instant now) {
        return new WebhookEndpoint(id, merchantId, validateUrl(url), description == null ? null : validateDescription(description),
                validateEvents(events), Status.ENABLED, 1, null, now, now, 0);
    }

    /** Signing secret, Stripe-style prefix; the HMAC key is the UTF-8 bytes of the whole string. */
    public static String newSigningSecret(SecureRandom random) {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return "whsec_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    public static String validateUrl(String url) {
        if (url == null || url.length() > 2048) throw invalidUrl("is required (max 2048 characters)");
        URI uri;
        try {
            uri = new URI(url);
        } catch (URISyntaxException e) {
            throw invalidUrl("is not a valid URL");
        }
        if (!"https".equalsIgnoreCase(uri.getScheme())) throw invalidUrl("must use https");
        if (uri.getRawUserInfo() != null) throw invalidUrl("must not contain credentials");
        String host = uri.getHost();
        if (host == null || host.isBlank()) throw invalidUrl("must have a host");
        host = IDN.toASCII(host).toLowerCase(Locale.ROOT);
        if (host.startsWith("[") || host.contains(":")) throw invalidUrl("must use a host name, not an IPv6 literal");
        if (IPV4.matcher(host).matches()) throw invalidUrl("must use a public host name, not an IP address");
        if (!host.contains(".") || host.equals("localhost") || INTERNAL_SUFFIXES.stream().anyMatch(host::endsWith)) {
            throw invalidUrl("must be a public host name");
        }
        if (uri.getPort() != -1 && uri.getPort() != 443 && uri.getPort() < 1024) throw invalidUrl("port must be 443 or above 1023");
        return url;
    }

    public static List<String> validateEvents(List<String> events) {
        if (events == null || events.isEmpty()) throw new DomainException("invalid_enabled_events", "enabled_events must not be empty.");
        if (events.contains("*")) {
            if (events.size() > 1) throw new DomainException("invalid_enabled_events", "'*' must be the only entry.");
            return List.of("*");
        }
        for (String e : events) {
            if (!EVENT_TYPES.contains(e)) throw new DomainException("invalid_enabled_events", "Unknown event type '" + e + "'.");
        }
        return events.stream().distinct().sorted().toList();
    }

    private static String validateDescription(String description) {
        if (description.length() > 200) throw new DomainException("invalid_description", "description: max 200 characters.");
        return description;
    }

    private static DomainException invalidUrl(String why) {
        return new DomainException("invalid_url", "url " + why + ".");
    }
}
