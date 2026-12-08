package com.payguard.gateway.edge;

import com.payguard.common.web.ApiException;
import com.payguard.common.web.RequestIdFilter;
import com.payguard.gateway.GatewayProperties;
import com.payguard.gateway.api.CredentialStore;
import com.payguard.gateway.api.CredentialStore.Credentials;
import com.payguard.gateway.api.HmacSignature;
import com.payguard.gateway.api.RedisGuards;
import com.payguard.gateway.bff.DashboardIdentity;
import com.payguard.gateway.edge.InternalTokenMinter.Identity;
import com.payguard.gateway.routing.RouteTable;
import com.payguard.gateway.routing.RouteTable.Audience;
import com.payguard.gateway.routing.RouteTable.Route;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.InputStream;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The edge pipeline. Merchant API: route → body → HMAC → key/merchant status → nonce → rate limit →
 * shed → internal JWT → proxy. Dashboard: route → session identity (Spring Security has already
 * checked the session and CSRF) → per-user rate limit → shed → internal JWT → proxy.
 */
@RestController
public class GatewayController {

    private static final Logger audit = LoggerFactory.getLogger("payguard.audit");
    private static final Duration MAX_SKEW = Duration.ofSeconds(300);
    private static final Pattern COUNTRY = Pattern.compile("^[A-Z]{2}$");
    private static final int DASHBOARD_RATE_PER_SECOND = 20;

    private final GatewayProperties props;
    private final CredentialStore credentials;
    private final RedisGuards guards;
    private final LoadShedder shedder;
    private final InternalTokenMinter tokens;
    private final UpstreamProxy proxy;
    private final DashboardIdentity dashboard;
    private final Clock clock;

    public GatewayController(GatewayProperties props, CredentialStore credentials, RedisGuards guards, LoadShedder shedder,
                             InternalTokenMinter tokens, UpstreamProxy proxy, DashboardIdentity dashboard, Clock clock) {
        this.props = props;
        this.credentials = credentials;
        this.guards = guards;
        this.shedder = shedder;
        this.tokens = tokens;
        this.proxy = proxy;
        this.dashboard = dashboard;
        this.clock = clock;
    }

    @RequestMapping("/v1/**")
    public void api(HttpServletRequest request, HttpServletResponse response) throws IOException {
        Route route = route(request, Audience.API);
        byte[] body = readBody(request);
        Credentials key = authenticate(request, body);

        RedisGuards.Decision rate = guards.take(key.keyId(), RouteTable.rateClass(request.getMethod(), request.getRequestURI()).name().toLowerCase(),
                key.rateLimitPerSecond());
        response.setHeader("RateLimit-Limit", Long.toString(rate.limit()));
        response.setHeader("RateLimit-Remaining", Long.toString(Math.max(0, rate.remaining())));
        response.setHeader("RateLimit-Reset", Long.toString((long) Math.ceil((double) (rate.limit() - rate.remaining()) / key.rateLimitPerSecond())));
        if (!rate.allowed()) {
            int retryAfter = (int) Math.max(1, Math.ceil(rate.retryAfterMillis() / 1000.0));
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "rate_limited", "Too many requests",
                    "Rate limit exceeded for this API key; retry after " + retryAfter + " s.", true, retryAfter);
        }
        Identity identity = new Identity(key.keyId(), key.merchantId(), List.copyOf(key.scopes()), List.of(), "api_key", "live".equals(key.mode()));
        forward(route, identity, request, body, response);
    }

    @RequestMapping("/dashboard/v1/**")
    public void dashboard(HttpServletRequest request, HttpServletResponse response) throws IOException {
        Route route = route(request, Audience.DASHBOARD);
        Identity identity = dashboard.identity(request);
        RedisGuards.Decision rate = guards.take("dash:" + identity.subject(), RouteTable.rateClass(request.getMethod(), request.getRequestURI())
                .name().toLowerCase(), DASHBOARD_RATE_PER_SECOND);
        if (!rate.allowed()) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "rate_limited", "Too many requests", "Slow down a little.", true, 1);
        }
        forward(route, identity, request, readBody(request), response);
    }

    private void forward(Route route, Identity identity, HttpServletRequest request, byte[] body, HttpServletResponse response)
            throws IOException {
        Runnable permit = null;
        if (!route.streaming()) {
            permit = shedder.tryAcquire(route.upstream(), route.audience());
            if (permit == null) {
                throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "overloaded", "Service unavailable",
                        "The service is busy; retry shortly.", true, 1);
            }
        }
        try {
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("Authorization", "Bearer " + tokens.mint(identity));
            String requestId = MDC.get(RequestIdFilter.MDC_KEY);
            if (requestId != null) headers.put(RequestIdFilter.HEADER, requestId);
            String country = request.getHeader(props.clientCountryHeader());
            if (country != null && COUNTRY.matcher(country).matches()) headers.put("X-PayGuard-Ip-Country", country);
            String traceparent = request.getHeader("traceparent");
            if (traceparent != null && traceparent.length() <= 128) headers.put("traceparent", traceparent);
            proxy.forward(props.upstream(route.upstream()), request, body, headers,
                    route.streaming() ? props.streamTimeout() : props.upstreamTimeout(), route.streaming(), response);
        } finally {
            if (permit != null) permit.run();
        }
    }

    private Credentials authenticate(HttpServletRequest request, byte[] body) {
        Optional<HmacSignature.Parsed> parsed = HmacSignature.parse(request.getHeader("Authorization"));
        if (parsed.isEmpty()) throw denied(null, "malformed_or_missing_authorization");
        HmacSignature.Parsed p = parsed.get();
        Instant now = clock.instant();
        if (Duration.between(Instant.ofEpochSecond(p.timestamp()), now).abs().compareTo(MAX_SKEW) > 0) throw denied(p.keyId(), "timestamp_out_of_range");

        Credentials key;
        try {
            key = credentials.find(p.keyId()).orElseThrow(() -> denied(p.keyId(), "unknown_key"));
        } catch (CredentialStore.Unavailable e) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "auth_unavailable", "Service unavailable",
                    "Authentication is temporarily unavailable; retry shortly.", true, 1);
        }
        String canonical = HmacSignature.canonical(request.getMethod(), request.getRequestURI(), request.getQueryString(), p.timestamp(),
                p.nonce(), body);
        if (!HmacSignature.verify(key.secret(), canonical, p.signature())) throw denied(p.keyId(), "bad_signature");
        if (!key.usable(now)) throw denied(p.keyId(), "key_" + key.status().toLowerCase());
        if ("SUSPENDED".equals(key.merchantStatus()) || "CLOSED".equals(key.merchantStatus())) {
            audit.warn("action=auth.denied key_id={} reason=merchant_{}", p.keyId(), key.merchantStatus().toLowerCase());
            throw ApiException.forbidden("merchant_suspended", "This account cannot use the API. Contact support.");
        }
        // Checked last, after the signature: unauthenticated clients can't burn other keys' nonces.
        if (!guards.firstUseOfNonce(p.keyId(), p.nonce())) throw denied(p.keyId(), "nonce_reused");
        return key;
    }

    /** One generic 401 for every authentication failure; the reason goes to the audit log only. */
    private static ApiException denied(String keyId, String reason) {
        audit.warn("action=auth.failed key_id={} reason={}", keyId, reason);
        return ApiException.unauthorized("Request signature is missing, invalid or expired.");
    }

    private static Route route(HttpServletRequest request, Audience audience) {
        return RouteTable.find(request.getRequestURI()).filter(r -> r.audience() == audience)
                .orElseThrow(() -> ApiException.notFound("route_not_found", "No such endpoint."));
    }

    private byte[] readBody(HttpServletRequest request) throws IOException {
        long declared = request.getContentLengthLong();
        if (declared > props.maxBodyBytes()) throw tooLarge();
        try (InputStream in = request.getInputStream()) {
            byte[] body = in.readNBytes(props.maxBodyBytes() + 1);
            if (body.length > props.maxBodyBytes()) throw tooLarge();
            return body;
        }
    }

    private static ApiException tooLarge() {
        return new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "body_too_large", "Payload too large", "The request body is too large.", false, null);
    }
}
