package com.payguard.analytics.api.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class DomainRulesTest {

    private static final UUID A = UUID.randomUUID();
    private static final UUID B = UUID.randomUUID();
    private static final UUID PLATFORM = new UUID(0, 0);
    private static final Instant T = Instant.parse("2026-04-14T10:00:00Z");

    @Test
    void picksTheFinestBucketWithinMaxPoints() {
        assertThat(Bucket.choose(new TimeRange(T, T.plusSeconds(3_600)), 500)).isEqualTo(Bucket.MINUTE);       // 60 points
        assertThat(Bucket.choose(new TimeRange(T, T.plusSeconds(86_400)), 500)).isEqualTo(Bucket.FIVE_MINUTES); // 288
        assertThat(Bucket.choose(new TimeRange(T, T.plusSeconds(7 * 86_400)), 500)).isEqualTo(Bucket.HOUR);    // 168
        assertThat(Bucket.choose(new TimeRange(T, T.plusSeconds(90L * 86_400)), 500)).isEqualTo(Bucket.DAY);   // 90
        assertThatThrownBy(() -> Bucket.choose(new TimeRange(T, T.plusSeconds(400L * 86_400)), 10))
                .isInstanceOf(AnalyticsException.class).hasMessageContaining("max_points=10");
    }

    @Test
    void alignmentWidensToWholeBuckets() {
        TimeRange r = new TimeRange(Instant.parse("2026-04-14T10:07:30Z"), Instant.parse("2026-04-14T11:00:00.001Z"));
        TimeRange h = r.aligned(Bucket.HOUR.size());
        assertThat(h.from()).isEqualTo(Instant.parse("2026-04-14T10:00:00Z"));
        assertThat(h.to()).isEqualTo(Instant.parse("2026-04-14T12:00:00Z"));
        assertThat(Bucket.HOUR.points(r)).isEqualTo(2);
        assertThat(new TimeRange(T, T.plusSeconds(3_600)).aligned(Bucket.HOUR.size())).isEqualTo(new TimeRange(T, T.plusSeconds(3_600)));
    }

    @Test
    void rangesAreValidated() {
        assertThatThrownBy(() -> TimeRange.of(T, T)).isInstanceOf(AnalyticsException.class).hasMessageContaining("before");
        assertThatThrownBy(() -> TimeRange.of(T, T.plusSeconds(401L * 86_400))).hasMessageContaining("400 days");
        assertThat(TimeRange.of(T, T.plusSeconds(400L * 86_400)).length().toDays()).isEqualTo(400);
    }

    @Test
    void merchantUsersAreConfinedToTheirTenant() {
        assertThat(Scope.resolve(A, Set.of("MERCHANT_ANALYST"), "session", null)).isEqualTo(new Scope.Merchant(A, false));
        assertThat(Scope.resolve(A, Set.of("MERCHANT_ADMIN"), "session", A)).isEqualTo(new Scope.Merchant(A, false));
        assertThatThrownBy(() -> Scope.resolve(A, Set.of("MERCHANT_ADMIN"), "session", B))
                .isInstanceOfSatisfying(AnalyticsException.class, e -> assertThat(e.code()).isEqualTo("tenant_mismatch"));
        assertThatThrownBy(() -> Scope.resolve(PLATFORM, Set.of("MERCHANT_ADMIN"), "session", null))
                .isInstanceOfSatisfying(AnalyticsException.class, e -> assertThat(e.code()).isEqualTo("tenant_required"));
    }

    @Test
    void opsUsersChooseScopeAndApiKeysAreRefused() {
        assertThat(Scope.resolve(PLATFORM, Set.of("OPS_ANALYST"), "session", null)).isEqualTo(new Scope.Platform());
        Scope crossTenant = Scope.resolve(PLATFORM, Set.of("PLATFORM_ADMIN"), "session", B);
        assertThat(crossTenant).isEqualTo(new Scope.Merchant(B, true));
        assertThat(crossTenant.audited()).isTrue();
        assertThat(new Scope.Merchant(A, false).audited()).isFalse();
        assertThatThrownBy(() -> Scope.resolve(A, Set.of("MERCHANT_ADMIN"), "api_key", null))
                .isInstanceOfSatisfying(AnalyticsException.class, e -> assertThat(e.code()).isEqualTo("dashboard_session_required"));
        assertThatThrownBy(() -> Scope.resolve(A, Set.of(), "session", null))
                .isInstanceOfSatisfying(AnalyticsException.class, e -> assertThat(e.code()).isEqualTo("role_required"));
    }

    @Test
    void ratesAreUndefinedWithoutAttempts() {
        Totals t = new Totals(5, 3, 0, 2, 1, 0, 0, 160, 3, 60_000, 1, 5_000);
        assertThat(t.metric(Metric.APPROVAL_RATE)).isEqualTo(0.6);
        assertThat(t.metric(Metric.AVERAGE_TICKET)).isEqualTo(20_000.0);
        assertThat(t.metric(Metric.AVERAGE_FRAUD_SCORE)).isEqualTo(32.0);
        assertThat(Totals.ZERO.metric(Metric.APPROVAL_RATE)).isNull();
        assertThat(Totals.ZERO.metric(Metric.ATTEMPTS)).isZero();
    }
}
