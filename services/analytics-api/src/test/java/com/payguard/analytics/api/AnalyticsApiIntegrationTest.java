package com.payguard.analytics.api;

import static com.payguard.analytics.api.ApiTestSupport.insertFraudDecision;
import static com.payguard.analytics.api.ApiTestSupport.insertPayments;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.payguard.analytics.api.ApiTestSupport.Payment;
import com.payguard.test.OpenApiContract;
import com.payguard.test.TestKeys;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The dashboard analytics API against real ClickHouse (production migrations, row policies and
 * reader roles). Merchant A's day: 5 payments between 10:00 and 12:00 UTC; merchant B has one
 * large payment in the same hour that must never leak into A's numbers.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ExtendWith(OutputCaptureExtension.class)
class AnalyticsApiIntegrationTest {

    private static final String SPEC = "dashboard/dashboard-v1.yaml";
    private static final String RANGE = "from=2026-04-14T10:00:00Z&to=2026-04-14T12:00:00Z";
    private static final UUID A = UUID.randomUUID();
    private static final UUID B = UUID.randomUUID();
    private static Payment p1, p2, p3, p4, p5;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) {
        ApiTestSupport.properties(r);
    }

    @Autowired
    TestRestTemplate http;

    private final ObjectMapper json = new ObjectMapper();

    @BeforeAll
    static void seed() {
        p1 = new Payment(A, at("10:00:10"), 10_000, 10).authorized().captured(at("10:00:10"));
        p2 = new Payment(A, at("10:05:00"), 20_000, 40).where("NG", "mastercard", "desktop").authorized().captured(at("10:05:00"));
        p3 = new Payment(A, at("10:30:00"), 900_000, 95).where("NG", "visa", "mobile").declinedByFraud();
        p4 = new Payment(A, at("11:10:00"), 7_000, 20).declinedByAcquirer("insufficient_funds");
        p5 = new Payment(A, at("11:20:00"), 30_000, 5).where("IN", "rupay", "mobile").authorized().captured(at("11:20:00"))
                .refunded(at("11:40:00"), 5_000);
        Payment other = new Payment(B, at("10:10:00"), 99_999, 3).authorized().captured(at("10:10:00"));
        insertPayments(p1, p2, p3, p4, p5, other);

        insertFraudDecision(A, p1.id, "APPROVE", 10, at("10:00:10"), 10_000);
        insertFraudDecision(A, p2.id, "APPROVE", 55, at("10:05:00"), 20_000);
        insertFraudDecision(A, p3.id, "DECLINE", 95, at("10:30:00"), 900_000);
        insertFraudDecision(B, other.id, "DECLINE", 99, at("10:10:00"), 99_999);
    }

    private static Instant at(String time) {
        return Instant.parse("2026-04-14T" + time + "Z");
    }

    @Test
    void summaryMatchesTheCountingRulesAndTheContract() throws Exception {
        JsonNode s = get(ApiTestSupport.merchantUser(A), "/dashboard/v1/analytics/summary?" + RANGE, 200);
        OpenApiContract.assertMatches(SPEC, "Summary", s);
        assertThat(s.get("currency").asText()).isEqualTo("INR");
        assertThat(s.get("attempts").asLong()).isEqualTo(5);
        assertThat(s.get("approved").asLong()).isEqualTo(3);
        assertThat(s.get("declined").asLong()).isEqualTo(2);
        assertThat(s.get("fraud_declined").asLong()).isEqualTo(1);
        assertThat(s.get("approval_rate").asDouble()).isEqualTo(0.6);
        assertThat(s.get("captured_amount").asLong()).isEqualTo(60_000);
        assertThat(s.get("refunded_amount").asLong()).isEqualTo(5_000);
        assertThat(s.get("average_ticket").asLong()).isEqualTo(20_000);
        assertThat(s.get("as_of").asText()).isEqualTo("2026-04-14T11:41:00Z"); // newest minute with data, end of it
    }

    @Test
    void timeseriesPicksHourBucketsForTwoHoursAtTenPoints() throws Exception {
        JsonNode t = get(ApiTestSupport.merchantUser(A),
                "/dashboard/v1/analytics/timeseries?" + RANGE + "&metrics=attempts,approval_rate,captured_amount&max_points=10", 200);
        OpenApiContract.assertMatches(SPEC, "Timeseries", t);
        assertThat(t.get("bucket").asText()).isEqualTo("hour");
        assertThat(t.get("timestamps")).extracting(JsonNode::asText).containsExactly("2026-04-14T10:00:00Z", "2026-04-14T11:00:00Z");
        assertThat(t.at("/series/attempts")).extracting(JsonNode::asDouble).containsExactly(3.0, 2.0);
        assertThat(t.at("/series/approval_rate/0").asDouble()).isEqualTo(2.0 / 3);
        assertThat(t.at("/series/approval_rate/1").asDouble()).isEqualTo(0.5);
        assertThat(t.at("/series/captured_amount")).extracting(JsonNode::asLong).containsExactly(30_000L, 30_000L);

        JsonNode minutes = get(ApiTestSupport.merchantUser(A),
                "/dashboard/v1/analytics/timeseries?from=2026-04-14T10:00:00Z&to=2026-04-14T10:10:00Z&metrics=attempts,approval_rate", 200);
        assertThat(minutes.get("bucket").asText()).isEqualTo("minute");
        assertThat(minutes.at("/series/attempts")).hasSize(10);
        assertThat(minutes.at("/series/attempts/5").asDouble()).isEqualTo(1.0);    // p2 at 10:05
        assertThat(minutes.at("/series/approval_rate/1").isNull()).isTrue();      // no attempts: undefined, not 0
    }

    @Test
    void breakdownCutsTopNAndSumsTheRestIntoOther() throws Exception {
        JsonNode b = get(ApiTestSupport.merchantUser(A), "/dashboard/v1/analytics/breakdown?" + RANGE + "&dimension=ip_country&limit=1", 200);
        b.get("rows").forEach(row -> OpenApiContract.assertMatches(SPEC, "BreakdownRow", row));
        assertThat(b.at("/rows/0/key").asText()).isEqualTo("IN");
        assertThat(b.at("/rows/0/attempts").asLong()).isEqualTo(3);
        assertThat(b.at("/rows/0/captured_amount").asLong()).isEqualTo(40_000);
        assertThat(b.at("/other/attempts").asLong()).isEqualTo(2);
        assertThat(b.at("/other/approved").asLong()).isEqualTo(1);

        JsonNode codes = get(ApiTestSupport.merchantUser(A), "/dashboard/v1/analytics/breakdown?" + RANGE + "&dimension=decline_code", 200);
        assertThat(codes.get("rows")).extracting(r -> r.get("key").asText()).containsExactly("fraud_declined", "insufficient_funds");
    }

    @Test
    void transactionsPageNewestFirstWithKeysetCursorAndLatestStatus() throws Exception {
        List<String> ids = new ArrayList<>();
        String cursor = null;
        int pages = 0;
        do {
            JsonNode page = get(ApiTestSupport.merchantUser(A), "/dashboard/v1/analytics/transactions?" + RANGE + "&limit=2"
                    + (cursor == null ? "" : "&cursor=" + cursor), 200);
            page.get("data").forEach(row -> {
                OpenApiContract.assertMatches(SPEC, "TransactionRow", row);
                ids.add(row.get("payment_id").asText());
            });
            cursor = page.get("next_cursor").isNull() ? null : page.get("next_cursor").asText();
            pages++;
        } while (cursor != null);

        assertThat(pages).isEqualTo(3);
        assertThat(ids).containsExactly(pid(p5), pid(p4), pid(p3), pid(p2), pid(p1));

        JsonNode first = get(ApiTestSupport.merchantUser(A), "/dashboard/v1/analytics/transactions?" + RANGE + "&limit=1", 200);
        assertThat(first.at("/data/0/status").asText()).isEqualTo("partially_refunded");
        assertThat(first.at("/data/0/amount_refunded").asLong()).isEqualTo(5_000);

        JsonNode declined = get(ApiTestSupport.merchantUser(A), "/dashboard/v1/analytics/transactions?" + RANGE + "&status=declined", 200);
        assertThat(declined.get("data")).extracting(r -> r.get("payment_id").asText()).containsExactly(pid(p4), pid(p3));
        JsonNode risky = get(ApiTestSupport.merchantUser(A), "/dashboard/v1/analytics/transactions?" + RANGE + "&min_fraud_score=90", 200);
        assertThat(risky.get("data")).extracting(r -> r.get("payment_id").asText()).containsExactly(pid(p3));
    }

    @Test
    void fraudAlertsAreDeclinesReviewsAndRiskyApprovals() throws Exception {
        JsonNode alerts = get(ApiTestSupport.merchantUser(A), "/dashboard/v1/analytics/fraud-alerts?since=2026-04-14T00:00:00Z", 200);
        alerts.forEach(a -> OpenApiContract.assertMatches(SPEC, "FraudAlert", a));
        assertThat(alerts).extracting(a -> a.get("payment_id").asText()).containsExactly(pid(p3), pid(p2));
        assertThat(alerts.get(0).get("decision").asText()).isEqualTo("decline");
    }

    @Test
    void merchantsCannotReachOtherTenants() throws Exception {
        String asA = ApiTestSupport.merchantUser(A);
        JsonNode denied = get(asA, "/dashboard/v1/analytics/summary?" + RANGE + "&merchant_id=" + B, 403);
        assertThat(denied.get("code").asText()).isEqualTo("tenant_mismatch");

        JsonNode tx = get(asA, "/dashboard/v1/analytics/transactions?" + RANGE + "&limit=500", 200);
        assertThat(tx.get("data")).allSatisfy(r -> assertThat(r.get("merchant_id").asText()).isEqualTo(A.toString()));

        // API keys can't use dashboard analytics, and requests without the gateway token are rejected.
        get(TestKeys.merchantToken(A, List.of("read")), "/dashboard/v1/analytics/summary?" + RANGE, 403);
        assertThat(http.getForEntity("/dashboard/v1/analytics/summary?" + RANGE, String.class).getStatusCode().value()).isEqualTo(401);
    }

    @Test
    void opsSeePlatformTotalsAndCrossTenantReadsAreAudited(CapturedOutput output) throws Exception {
        JsonNode platform = get(ApiTestSupport.opsUser(), "/dashboard/v1/analytics/summary?" + RANGE, 200);
        assertThat(platform.get("attempts").asLong()).isEqualTo(6);
        assertThat(platform.get("captured_amount").asLong()).isEqualTo(159_999);

        JsonNode asMerchant = get(ApiTestSupport.opsUser(), "/dashboard/v1/analytics/summary?" + RANGE + "&merchant_id=" + A, 200);
        assertThat(asMerchant.get("attempts").asLong()).isEqualTo(5);
        assertThat(output.getOut()).contains("action=analytics.read actor=ops-analyst-1 target=" + A + " operation=summary");
    }

    @Test
    void invalidParametersAreProblems() throws Exception {
        String asA = ApiTestSupport.merchantUser(A);
        assertThat(get(asA, "/dashboard/v1/analytics/summary?from=2026-04-14T12:00:00Z&to=2026-04-14T10:00:00Z", 400)
                .get("code").asText()).isEqualTo("invalid_range");
        assertThat(get(asA, "/dashboard/v1/analytics/summary?from=2025-01-01T00:00:00Z&to=2026-04-14T00:00:00Z", 400)
                .get("code").asText()).isEqualTo("range_too_long");
        assertThat(get(asA, "/dashboard/v1/analytics/timeseries?" + RANGE + "&metrics=attempts,bogus", 400)
                .get("code").asText()).isEqualTo("invalid_metric");
        assertThat(get(asA, "/dashboard/v1/analytics/transactions?" + RANGE + "&cursor=not-a-cursor", 400)
                .get("code").asText()).isEqualTo("invalid_cursor");
        assertThat(get(asA, "/dashboard/v1/analytics/transactions?" + RANGE + "&status=shipped", 400)
                .get("code").asText()).isEqualTo("invalid_status");
        JsonNode problem = get(asA, "/dashboard/v1/analytics/breakdown?" + RANGE + "&dimension=merchant_id", 400);
        OpenApiContract.assertMatches(SPEC, "Problem", problem);
    }

    // ---------------------------------------------------------------------------------------

    private JsonNode get(String token, String path, int expectedStatus) throws Exception {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        ResponseEntity<String> response = http.exchange(path, HttpMethod.GET, new HttpEntity<>(headers), String.class);
        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(expectedStatus);
        return json.readTree(response.getBody());
    }

    private static String pid(Payment p) {
        return "pay_" + p.id.toString().replace("-", "");
    }
}
