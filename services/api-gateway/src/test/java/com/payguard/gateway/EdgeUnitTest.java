package com.payguard.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.payguard.gateway.api.HmacSignature;
import com.payguard.gateway.edge.LoadShedder;
import com.payguard.gateway.routing.RouteTable;
import com.payguard.gateway.routing.RouteTable.Audience;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class EdgeUnitTest {

    private static final String KEY = "pk_test_AbCdEfGhIjKlMnOpQrStUvWx";

    @Test
    void canonicalStringSortsTheQueryAndHashesTheBody() {
        String c = HmacSignature.canonical("GET", "/v1/payments", "limit=10&created_gte=2026-01-01&a=1", 1733400000L,
                "6f1c2b3a-0000-4000-8000-000000000001", new byte[0]);
        assertThat(c).isEqualTo("GET\n/v1/payments\na=1&created_gte=2026-01-01&limit=10\n1733400000\n6f1c2b3a-0000-4000-8000-000000000001\n"
                + "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855");
    }

    @Test
    void signaturesVerifyOnlyForTheSameRequest() {
        byte[] body = "{\"amount\":1000}".getBytes(StandardCharsets.UTF_8);
        String header = HmacSignature.header(KEY, "sk_secret", "POST", "/v1/payments", null, 1733400000L, "nonce-0123456789abcdef", body);
        HmacSignature.Parsed p = HmacSignature.parse(header).orElseThrow();
        assertThat(p.keyId()).isEqualTo(KEY);
        String canonical = HmacSignature.canonical("POST", "/v1/payments", null, p.timestamp(), p.nonce(), body);
        assertThat(HmacSignature.verify("sk_secret", canonical, p.signature())).isTrue();
        assertThat(HmacSignature.verify("sk_other", canonical, p.signature())).isFalse();
        String tampered = HmacSignature.canonical("POST", "/v1/payments", null, p.timestamp(), p.nonce(),
                "{\"amount\":9000}".getBytes(StandardCharsets.UTF_8));
        assertThat(HmacSignature.verify("sk_secret", tampered, p.signature())).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Bearer abc",
            "PG1-HMAC-SHA256 keyId=pk_test_short, ts=1, nonce=nonce-0123456789abcdef, sig=AAAA",
            "PG1-HMAC-SHA256 keyId=pk_test_AbCdEfGhIjKlMnOpQrStUvWx, ts=x, nonce=nonce-0123456789abcdef, sig=AAAA",
            "PG1-HMAC-SHA256 keyId=pk_test_AbCdEfGhIjKlMnOpQrStUvWx, ts=1, nonce=nonce-0123456789abcdef, sig=AAAA, ts=2",
            "PG1-HMAC-SHA256 keyId=pk_test_AbCdEfGhIjKlMnOpQrStUvWx, ts=1, nonce=bad nonce, sig=AAAA",
            "PG1-HMAC-SHA256 keyId=pk_test_AbCdEfGhIjKlMnOpQrStUvWx, ts=1, nonce=nonce-0123456789abcdef"})
    void malformedHeadersAreRejected(String header) {
        assertThat(HmacSignature.parse(header)).isEmpty();
    }

    @Test
    void routesAreExplicitAndTraversalIsNeverForwarded() {
        assertThat(RouteTable.find("/v1/payments").orElseThrow().upstream()).isEqualTo("payment");
        assertThat(RouteTable.find("/v1/payments/pay_123/capture").orElseThrow().upstream()).isEqualTo("payment");
        assertThat(RouteTable.find("/v1/balance").orElseThrow().upstream()).isEqualTo("ledger");
        assertThat(RouteTable.find("/dashboard/v1/merchant/webhook-endpoints/abc/deliveries").orElseThrow().upstream()).isEqualTo("notification");
        assertThat(RouteTable.find("/dashboard/v1/merchant/webhook-endpoints/abc").orElseThrow().upstream()).isEqualTo("merchant");
        assertThat(RouteTable.find("/dashboard/v1/analytics/live").orElseThrow().streaming()).isTrue();
        assertThat(RouteTable.find("/dashboard/v1/reviews/pay_123/decision").orElseThrow().upstream()).isEqualTo("payment");
        assertThat(RouteTable.find("/v1/paymentsx")).isEmpty();
        assertThat(RouteTable.find("/internal/v1/api-keys/x/credentials")).isEmpty();
        assertThat(RouteTable.find("/v1/payments/../../internal/v1/api-keys")).isEmpty();
        assertThat(RouteTable.find("/v1/payments/%2e%2e/internal")).isEmpty();
        assertThat(RouteTable.rateClass("POST", "/v1/payouts")).isEqualTo(RouteTable.RateClass.PAYOUTS);
        assertThat(RouteTable.rateClass("GET", "/v1/payments")).isEqualTo(RouteTable.RateClass.READS);
    }

    @Test
    void dashboardTrafficIsShedBeforeMerchantApiTraffic() {
        LoadShedder shedder = new LoadShedder(10);
        List<Runnable> permits = new ArrayList<>();
        for (int i = 0; i < 7; i++) permits.add(shedder.tryAcquire("payment", Audience.DASHBOARD));
        assertThat(permits).doesNotContainNull();
        assertThat(shedder.tryAcquire("payment", Audience.DASHBOARD)).as("dashboard capped at 70%").isNull();
        for (int i = 0; i < 3; i++) permits.add(shedder.tryAcquire("payment", Audience.API));
        assertThat(permits).doesNotContainNull();
        assertThat(shedder.tryAcquire("payment", Audience.API)).as("full").isNull();
        assertThat(shedder.tryAcquire("ledger", Audience.API)).as("per upstream").isNotNull();
        permits.forEach(Runnable::run);
        assertThat(shedder.inFlight("payment")).isZero();
    }
}
