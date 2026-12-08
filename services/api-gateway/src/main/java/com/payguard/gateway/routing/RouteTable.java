package com.payguard.gateway.routing;

import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Which upstream serves a path. First match wins; more specific routes come first. Unknown paths
 * are 404 at the edge, so nothing unlisted is ever reachable from the internet.
 */
public final class RouteTable {

    public enum Audience { API, DASHBOARD }

    /** Overload priority (ADR-0016 §3): payment writes > reads > dashboard. */
    public enum RateClass { PAYMENTS, PAYOUTS, READS }

    public record Route(String name, Pattern path, String upstream, Audience audience, boolean streaming) {
        public boolean matches(String uri) {
            return path.matcher(uri).matches();
        }
    }

    private static final List<Route> ROUTES = List.of(
            route("payments", "/v1/payments(/.*)?", "payment", Audience.API, false),
            route("refunds", "/v1/refunds(/.*)?", "payment", Audience.API, false),
            route("payouts", "/v1/payouts(/.*)?", "payment", Audience.API, false),
            route("balance", "/v1/balance", "ledger", Audience.API, false),
            route("analytics-live", "/dashboard/v1/analytics/live", "analytics", Audience.DASHBOARD, true),
            route("analytics", "/dashboard/v1/analytics/[a-z-]+", "analytics", Audience.DASHBOARD, false),
            route("webhook-deliveries", "/dashboard/v1/merchant/webhook-endpoints/[^/]+/deliveries(/.*)?", "notification",
                    Audience.DASHBOARD, false),
            route("merchant", "/dashboard/v1/merchant/.+", "merchant", Audience.DASHBOARD, false),
            route("admin", "/dashboard/v1/admin/.+", "merchant", Audience.DASHBOARD, false),
            route("reviews", "/dashboard/v1/reviews(/.*)?", "payment", Audience.DASHBOARD, false));

    private RouteTable() {}

    private static Route route(String name, String regex, String upstream, Audience audience, boolean streaming) {
        return new Route(name, Pattern.compile(regex), upstream, audience, streaming);
    }

    public static Optional<Route> find(String uri) {
        if (uri.contains("..") || uri.contains("//") || uri.contains("%2e") || uri.contains("%2E") || uri.contains("%2f") || uri.contains("%2F")) {
            return Optional.empty(); // never forward path-traversal tricks
        }
        return ROUTES.stream().filter(r -> r.matches(uri)).findFirst();
    }

    public static RateClass rateClass(String method, String uri) {
        if ("GET".equals(method) || "HEAD".equals(method)) return RateClass.READS;
        return uri.startsWith("/v1/payouts") ? RateClass.PAYOUTS : RateClass.PAYMENTS;
    }
}
