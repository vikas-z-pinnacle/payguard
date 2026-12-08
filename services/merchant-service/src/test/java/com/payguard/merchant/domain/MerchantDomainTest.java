package com.payguard.merchant.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.payguard.merchant.domain.Access.Permission;
import com.payguard.merchant.domain.MerchantTypes.DomainException;
import com.payguard.merchant.domain.MerchantTypes.FallbackMode;
import com.payguard.merchant.domain.MerchantTypes.FraudPolicy;
import com.payguard.merchant.domain.MerchantTypes.Merchant;
import com.payguard.merchant.domain.MerchantTypes.Status;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class MerchantDomainTest {

    private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");
    private static final UUID M = UUID.randomUUID();

    private static String code(Runnable r) {
        try {
            r.run();
        } catch (DomainException e) {
            return e.code();
        }
        throw new AssertionError("expected a DomainException");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "http://merchant.example/hooks",            // not https
            "https://user:pw@merchant.example/hooks",   // credentials
            "https://10.0.0.5/hooks",                   // private IP literal
            "https://169.254.169.254/latest/meta-data", // cloud metadata
            "https://[::1]/hooks",                      // IPv6 literal
            "https://localhost/hooks",
            "https://payment-service.payguard.svc.cluster.local/x",
            "https://intranet/hooks",                   // no dot: internal name
            "https://merchant.example:22/hooks"         // privileged non-443 port
    })
    void webhookUrlsThatCouldReachInternalSystemsAreRejected(String url) {
        assertThat(code(() -> WebhookEndpoints.validateUrl(url))).isEqualTo("invalid_url");
    }

    @Test
    void publicHttpsUrlsAndKnownEventsAreAccepted() {
        assertThat(WebhookEndpoints.validateUrl("https://hooks.merchant.example:8443/payguard")).isNotNull();
        assertThat(WebhookEndpoints.validateEvents(List.of("payment.captured", "payment.authorized", "payment.captured")))
                .containsExactly("payment.authorized", "payment.captured");
        assertThat(WebhookEndpoints.validateEvents(List.of("*"))).containsExactly("*");
        assertThat(code(() -> WebhookEndpoints.validateEvents(List.of("*", "payment.captured")))).isEqualTo("invalid_enabled_events");
        assertThat(code(() -> WebhookEndpoints.validateEvents(List.of("payment.shipped")))).isEqualTo("invalid_enabled_events");
    }

    @Test
    void rotationKeepsThePreviousSecretForTheOverlapOnly() {
        var ep = WebhookEndpoints.create(UUID.randomUUID(), M, "https://hooks.merchant.example/x", List.of("*"), null, NOW);
        var rotated = ep.rotated(Duration.ofHours(24), NOW);
        assertThat(rotated.secretVersion()).isEqualTo(2);
        assertThat(rotated.previousSecretExpiresAt()).isEqualTo(NOW.plus(Duration.ofHours(24)));
        assertThat(ep.rotated(Duration.ZERO, NOW).previousSecretExpiresAt()).isNull();
        assertThat(code(() -> ep.rotated(Duration.ofHours(200), NOW))).isEqualTo("invalid_overlap");
        assertThat(code(() -> ep.deleted(NOW).rotated(Duration.ZERO, NOW))).isEqualTo("endpoint_not_found");
    }

    @Test
    void apiKeysHaveWellFormedIdsScopedSecretsAndExpiry() {
        ApiKeys.Issued issued = ApiKeys.issue(M, ApiKeys.Mode.live, List.of("read", "payments:write"), "checkout", NOW.plusSeconds(60),
                "user-1", NOW, new SecureRandom());
        assertThat(issued.key().id()).matches("^pk_live_[0-9A-Za-z]{24}$");
        assertThat(issued.secret()).startsWith("sk_").hasSize(46);
        assertThat(issued.key().secretHint()).isEqualTo(issued.secret().substring(42));
        assertThat(issued.key().scopes()).containsExactly("payments:write", "read");
        assertThat(issued.key().effectiveStatus(NOW)).isEqualTo(ApiKeys.Status.ACTIVE);
        assertThat(issued.key().effectiveStatus(NOW.plusSeconds(60))).isEqualTo(ApiKeys.Status.EXPIRED);
        assertThat(code(() -> ApiKeys.issue(M, ApiKeys.Mode.test, List.of("admin"), null, null, "u", NOW, new SecureRandom())))
                .isEqualTo("invalid_scopes");
    }

    @Test
    void statusTransitionsAndFraudPolicyRules() {
        Merchant m = Merchant.create(M, "Acme Pvt Ltd", "Acme", "IN", "INR", "5411", null, NOW);
        assertThat(m.withStatus(Status.FROZEN, NOW).withStatus(Status.ACTIVE, NOW).status()).isEqualTo(Status.ACTIVE);
        Merchant closed = m.withStatus(Status.CLOSED, NOW);
        assertThat(code(() -> closed.withStatus(Status.ACTIVE, NOW))).isEqualTo("invalid_status_transition");
        assertThat(code(() -> closed.withSettings("x", FraudPolicy.DEFAULT, NOW))).isEqualTo("merchant_closed");
        assertThat(code(() -> new FraudPolicy(FallbackMode.THRESHOLD, 0, 85, 60))).isEqualTo("invalid_fraud_policy");
        assertThat(code(() -> Merchant.create(M, "Acme", "Acme", "india", "INR", "5411", null, NOW))).isEqualTo("invalid_country");
    }

    @Test
    void accessFollowsRolesAndTenancy() {
        UUID other = UUID.randomUUID();
        Access dev = Access.resolve("u", M, Set.of("MERCHANT_DEVELOPER"), "session", null);
        assertThat(dev.allows(Permission.MANAGE_TEST_KEYS)).isTrue();
        assertThat(dev.allows(Permission.MANAGE_LIVE_KEYS)).isFalse();
        assertThat(dev.allows(Permission.WRITE_SETTINGS)).isFalse();
        Access analyst = Access.resolve("u", M, Set.of("MERCHANT_ANALYST"), "session", M);
        assertThat(analyst.allows(Permission.READ_SETTINGS)).isTrue();
        assertThat(analyst.allows(Permission.READ_KEYS)).isFalse();
        assertThat(code(() -> Access.resolve("u", M, Set.of("MERCHANT_ADMIN"), "session", other))).isEqualTo("tenant_mismatch");
        assertThat(code(() -> Access.resolve("u", M, Set.of("MERCHANT_ADMIN"), "api_key", null))).isEqualTo("dashboard_session_required");
        Access ops = Access.resolve("ops", new UUID(0, 0), Set.of("OPS_ANALYST"), "session", other);
        assertThat(ops.merchantId()).isEqualTo(other);
        assertThat(ops.allows(Permission.READ_KEYS)).isTrue();
        assertThat(ops.allows(Permission.PLATFORM_ADMIN)).isFalse();
        assertThatThrownBy(() -> Access.resolve("ops", new UUID(0, 0), Set.of("PLATFORM_ADMIN"), "session", null))
                .isInstanceOf(DomainException.class).hasMessageContaining("merchant_id");
    }
}
