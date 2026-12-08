package com.payguard.gateway.bff;

import com.fasterxml.jackson.databind.JsonNode;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.payguard.common.web.ApiException;
import com.payguard.gateway.edge.InternalTokenMinter.Identity;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.web.client.RestClient;

/**
 * Turns the signed-in dashboard session into the identity the gateway asserts to services.
 * <ul>
 *   <li>Platform roles (PLATFORM_ADMIN, OPS_ANALYST) come from the IdP token (MFA enforced there).</li>
 *   <li>Merchant roles come from merchant-service memberships (per merchant).</li>
 *   <li>The active merchant is {@code merchant_id} if the user is a member of it, else their first membership.</li>
 * </ul>
 */
public class DashboardIdentity {

    public static final Set<String> PLATFORM_ROLES = Set.of("PLATFORM_ADMIN", "OPS_ANALYST");
    public static final UUID PLATFORM = new UUID(0L, 0L);

    public record Membership(UUID merchantId, String displayName, String role) {}

    public record User(String subject, String name, String email, List<String> platformRoles, List<Membership> memberships) {}

    private final RestClient merchantService;
    private final String rolesClaim;
    private final Duration absoluteTimeout;
    private final Clock clock;
    private final boolean livemode;
    private final Cache<String, List<Membership>> memberships = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofSeconds(60)).maximumSize(50_000).build();

    public DashboardIdentity(String merchantServiceUrl, String rolesClaim, Duration absoluteTimeout, Clock clock, boolean livemode) {
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofMillis(500)).build());
        factory.setReadTimeout(Duration.ofMillis(500));
        this.merchantService = RestClient.builder().baseUrl(merchantServiceUrl).requestFactory(factory).build();
        this.rolesClaim = rolesClaim;
        this.absoluteTimeout = absoluteTimeout;
        this.clock = clock;
        this.livemode = livemode;
    }

    public User user(HttpServletRequest request) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !(auth.getPrincipal() instanceof OidcUser oidc)) throw ApiException.unauthorized("Sign in to continue.");
        HttpSession session = request.getSession(false);
        if (session != null && Instant.ofEpochMilli(session.getCreationTime()).plus(absoluteTimeout).isBefore(clock.instant())) {
            session.invalidate(); // 8 h absolute session lifetime (ADR-0013 §3)
            SecurityContextHolder.clearContext();
            throw ApiException.unauthorized("Your session expired; sign in again.");
        }
        List<String> platformRoles = new ArrayList<>();
        Object claim = oidc.getClaims().get(rolesClaim);
        if (claim instanceof Collection<?> values) {
            for (Object v : values) if (PLATFORM_ROLES.contains(String.valueOf(v))) platformRoles.add(String.valueOf(v));
        }
        List<Membership> ms = platformRoles.isEmpty() ? memberships(oidc.getSubject()) : List.of();
        return new User(oidc.getSubject(), oidc.getFullName(), oidc.getEmail(), List.copyOf(platformRoles), ms);
    }

    public Identity identity(HttpServletRequest request) {
        User u = user(request);
        if (!u.platformRoles().isEmpty()) {
            return new Identity(u.subject(), PLATFORM, List.of(), u.platformRoles(), "session", livemode);
        }
        if (u.memberships().isEmpty()) throw ApiException.forbidden("no_merchant_access", "Your account is not a member of any merchant.");
        String requested = queryParam(request, "merchant_id");
        Membership active = u.memberships().stream().filter(m -> m.merchantId().toString().equals(requested)).findFirst()
                .orElse(u.memberships().getFirst());
        return new Identity(u.subject(), active.merchantId(), List.of(), List.of(active.role()), "session", livemode);
    }

    /** From the query string only: never getParameter(), which can consume a form body. */
    static String queryParam(HttpServletRequest request, String name) {
        String q = request.getQueryString();
        if (q == null) return null;
        for (String pair : q.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).equals(name)) return java.net.URLDecoder.decode(pair.substring(eq + 1), java.nio.charset.StandardCharsets.UTF_8);
        }
        return null;
    }

    private List<Membership> memberships(String subject) {
        return memberships.get(subject, s -> {
            try {
                JsonNode list = merchantService.get().uri("/internal/v1/members/{s}/merchants", s).retrieve().body(JsonNode.class);
                List<Membership> out = new ArrayList<>();
                if (list != null) {
                    for (JsonNode m : list) {
                        out.add(new Membership(UUID.fromString(m.get("merchant_id").asText()), m.get("display_name").asText(), m.get("role").asText()));
                    }
                }
                return List.copyOf(out);
            } catch (RuntimeException e) {
                throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "dependency_unavailable", "Service unavailable",
                        "Your merchant access could not be loaded; retry shortly.", true, 1);
            }
        });
    }
}
