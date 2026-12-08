package com.payguard.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.payguard.common.db.UuidV7;
import com.payguard.ledger.application.LedgerPorts.AccountBalance;
import com.payguard.ledger.application.LedgerPorts.LedgerStore;
import com.payguard.ledger.application.PostingService;
import com.payguard.ledger.application.PostingService.BatchResult;
import com.payguard.ledger.application.PostingService.Kind;
import com.payguard.ledger.application.PostingService.PaymentEvent;
import com.payguard.ledger.application.SettlementService;
import com.payguard.ledger.domain.Ledger.AccountType;
import com.payguard.test.OpenApiContract;
import com.payguard.test.TestKeys;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

/** Real PostgreSQL (as ledger_app: grants, RLS and the balance trigger all apply), real HTTP. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.kafka.listener.auto-startup=false", "payguard.ledger.settlement-cron=-"})
class LedgerIntegrationTest {

    private static final String INTERNAL = "internal/ledger-internal-v1.yaml";

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        LedgerTestSupport.database(r);
    }

    @Autowired PostingService postings;
    @Autowired SettlementService settlement;
    @Autowired LedgerStore store;
    @Autowired TransactionTemplate tx;
    @Autowired TestRestTemplate http;
    private final ObjectMapper json = new ObjectMapper();
    private final Clock clock = Clock.systemUTC();

    private PaymentEvent captured(UUID merchant, UUID payment, long amount) {
        return new PaymentEvent(Kind.CAPTURED, merchant, payment, null, amount, "INR", Instant.now());
    }

    private long balance(UUID merchant, AccountType type) {
        return settlement.balances(merchant).stream().filter(b -> b.type() == type).mapToLong(AccountBalance::balanceMinor).sum();
    }

    /** Capture 100.00 (2% fee) and settle it, leaving 98.00 available. */
    private UUID merchantWithAvailableFunds() {
        UUID merchant = UUID.randomUUID();
        postings.apply(List.of(captured(merchant, UuidV7.generate(clock), 10_000)));
        settlement.settle(Instant.now().plusSeconds(1));
        assertThat(balance(merchant, AccountType.MERCHANT_AVAILABLE)).isEqualTo(9_800);
        return merchant;
    }

    @Test
    void captureIsPostedExactlyOnceEvenWhenTheEventIsReplayed() throws Exception {
        UUID merchant = UUID.randomUUID();
        UUID payment = UuidV7.generate(clock);

        BatchResult first = postings.apply(List.of(captured(merchant, payment, 10_000)));
        BatchResult replay = postings.apply(List.of(captured(merchant, payment, 10_000), captured(merchant, payment, 10_000)));

        assertThat(first.posted()).isEqualTo(1);
        assertThat(replay.posted()).isZero();
        assertThat(replay.replayed()).isEqualTo(2);
        assertThat(balance(merchant, AccountType.MERCHANT_PENDING)).isEqualTo(9_800);
        assertThat(LedgerTestSupport.outboxEvents(payment, "JournalEntryPosted")).isEqualTo(1);
    }

    @Test
    void refundReducesPendingAndReversalUndoesACapture() {
        UUID merchant = UUID.randomUUID();
        UUID refunded = UuidV7.generate(clock);
        UUID reversed = UuidV7.generate(clock);
        postings.apply(List.of(captured(merchant, refunded, 10_000), captured(merchant, reversed, 5_000)));
        postings.apply(List.of(new PaymentEvent(Kind.REFUNDED, merchant, refunded, UuidV7.generate(clock), 3_000, "INR", Instant.now())));
        assertThat(balance(merchant, AccountType.MERCHANT_PENDING)).isEqualTo(9_800 + 4_900 - 3_000);

        postings.apply(List.of(new PaymentEvent(Kind.REVERSED, merchant, reversed, null, 5_000, "INR", Instant.now())));
        assertThat(balance(merchant, AccountType.MERCHANT_PENDING)).isEqualTo(9_800 - 3_000);
    }

    @Test
    void reversalOfACaptureThatWasNeverPostedIsANoOp() {
        UUID merchant = UUID.randomUUID();
        BatchResult r = postings.apply(List.of(new PaymentEvent(Kind.REVERSED, merchant, UuidV7.generate(clock), null, 5_000, "INR", Instant.now())));
        assertThat(r.ignored()).isEqualTo(1);
        assertThat(r.posted()).isZero();
    }

    @Test
    void frozenMerchantsCapturesAreRejectedForCompensation() throws Exception {
        UUID merchant = UUID.randomUUID();
        UUID payment = UuidV7.generate(clock);
        tx.executeWithoutResult(s -> {
            store.systemContext();
            store.upsertMerchantStatus(merchant, "FROZEN", 5);
            store.upsertMerchantStatus(merchant, "ACTIVE", 4);           // older version: ignored
        });

        BatchResult r = postings.apply(List.of(captured(merchant, payment, 10_000)));

        assertThat(r.rejected()).isEqualTo(1);
        assertThat(balance(merchant, AccountType.MERCHANT_PENDING)).isZero();
        assertThat(LedgerTestSupport.outboxEvents(payment, "LedgerPostingRejected")).isEqualTo(1);
    }

    @Test
    void settlementMovesPendingToAvailableOncePerCutoff() {
        UUID merchant = UUID.randomUUID();
        postings.apply(List.of(captured(merchant, UuidV7.generate(clock), 10_000)));
        Instant cutoff = Instant.now().plusSeconds(1);
        settlement.settle(cutoff);
        settlement.settle(cutoff);                                        // same cutoff: idempotent
        assertThat(balance(merchant, AccountType.MERCHANT_PENDING)).isZero();
        assertThat(balance(merchant, AccountType.MERCHANT_AVAILABLE)).isEqualTo(9_800);
    }

    @Test
    void reservationLifecycleOverHttpFollowsTheContract() throws Exception {
        UUID merchant = merchantWithAvailableFunds();
        UUID payout = UuidV7.generate(clock);

        ResponseEntity<String> created = post("/internal/v1/reservations", reserveBody(payout, merchant, 5_000));
        assertThat(created.getStatusCode().value()).isEqualTo(201);
        JsonNode body = json.readTree(created.getBody());
        OpenApiContract.assertMatches(INTERNAL, "Reservation", body);
        assertThat(body.get("available_after").asLong()).isEqualTo(4_800);

        ResponseEntity<String> again = post("/internal/v1/reservations", reserveBody(payout, merchant, 5_000));
        assertThat(again.getStatusCode().value()).as("idempotent replay").isEqualTo(200);

        ResponseEntity<String> tooMuch = post("/internal/v1/reservations", reserveBody(UuidV7.generate(clock), merchant, 6_000));
        assertThat(tooMuch.getStatusCode().value()).isEqualTo(422);
        JsonNode problem = json.readTree(tooMuch.getBody());
        OpenApiContract.assertMatches(INTERNAL, "Problem", problem);
        assertThat(problem.get("code").asText()).isEqualTo("insufficient_balance");

        ResponseEntity<String> released = post("/internal/v1/reservations/" + payout + "/release", "");
        assertThat(json.readTree(released.getBody()).get("status").asText()).isEqualTo("RELEASED");
        assertThat(balance(merchant, AccountType.MERCHANT_AVAILABLE)).isEqualTo(9_800);
        assertThat(post("/internal/v1/reservations/" + payout + "/settle", "").getStatusCode().value()).isEqualTo(409);
    }

    @Test
    void concurrentPayoutsCanNeverOverspendTheBalance() throws Exception {
        UUID merchant = merchantWithAvailableFunds();                     // 98.00 available
        ExecutorService pool = Executors.newFixedThreadPool(10);
        List<Callable<Integer>> attempts = new ArrayList<>();
        for (int i = 0; i < 10; i++) {                                    // 10 x 20.00 requested
            UUID payout = UuidV7.generate(clock);
            attempts.add(() -> post("/internal/v1/reservations", reserveBody(payout, merchant, 2_000)).getStatusCode().value());
        }
        List<Integer> statuses = new ArrayList<>();
        for (Future<Integer> f : pool.invokeAll(attempts)) statuses.add(f.get());
        pool.shutdown();

        assertThat(statuses).filteredOn(s -> s == 201).hasSize(4);       // 4 x 20.00 = 80.00 fits
        assertThat(statuses).filteredOn(s -> s == 422).hasSize(6);
        assertThat(balance(merchant, AccountType.MERCHANT_AVAILABLE)).isEqualTo(1_800);
        assertThat(balance(merchant, AccountType.MERCHANT_RESERVED)).isEqualTo(8_000);
    }

    @Test
    void publicBalanceIsScopedToTheCallersTenant() throws Exception {
        UUID merchant = merchantWithAvailableFunds();

        ResponseEntity<String> own = get("/v1/balance", TestKeys.merchantToken(merchant, List.of("read")));
        assertThat(own.getStatusCode().value()).isEqualTo(200);
        JsonNode body = json.readTree(own.getBody());
        OpenApiContract.assertMatches("public/payguard-v1.yaml", "Balance", body);
        assertThat(body.get("available").get(0).get("amount").asLong()).isEqualTo(9_800);

        JsonNode other = json.readTree(get("/v1/balance", TestKeys.merchantToken(UUID.randomUUID(), List.of("read"))).getBody());
        assertThat(other.get("available")).isEmpty();
        assertThat(get("/v1/balance", null).getStatusCode().value()).isEqualTo(401);
        assertThat(get("/v1/balance", TestKeys.merchantToken(merchant, List.of("payments:write"))).getStatusCode().value()).isEqualTo(403);
    }

    private static String reserveBody(UUID payout, UUID merchant, long amount) {
        return """
                {"payout_id":"%s","merchant_id":"%s","amount":%d,"currency":"INR"}""".formatted(payout, merchant, amount);
    }

    private ResponseEntity<String> post(String path, String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return http.postForEntity(path, new HttpEntity<>(body, headers), String.class);
    }

    private ResponseEntity<String> get(String path, String token) {
        HttpHeaders headers = new HttpHeaders();
        if (token != null) headers.setBearerAuth(token);
        return http.exchange(path, HttpMethod.GET, new HttpEntity<>(headers), String.class);
    }
}
