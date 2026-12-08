package com.payguard.ledger.adapter.in.web;

import com.payguard.common.web.ApiException;
import com.payguard.common.web.Caller;
import com.payguard.ledger.application.LedgerPorts.AccountBalance;
import com.payguard.ledger.application.LedgerPorts.Reservation;
import com.payguard.ledger.application.ReservationService;
import com.payguard.ledger.application.ReservationService.Outcome;
import com.payguard.ledger.application.ReservationService.ReservationStateException;
import com.payguard.ledger.application.SettlementService;
import com.payguard.ledger.domain.Ledger.AccountType;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Internal API (contracts/openapi/internal/ledger-internal-v1.yaml) and the public
 * GET /v1/balance (contracts/openapi/public/payguard-v1.yaml). JSON is snake_case.
 */
@RestController
public class LedgerControllers {

    private final ReservationService reservations;
    private final SettlementService balances;
    private final Clock clock;

    public LedgerControllers(ReservationService reservations, SettlementService balances, Clock clock) {
        this.reservations = reservations;
        this.balances = balances;
        this.clock = clock;
    }

    public record ReserveRequest(@NotNull UUID payoutId, @NotNull UUID merchantId, @Positive long amount,
            @NotNull @Pattern(regexp = "^[A-Z]{3}$") String currency) {}

    public record ReservationDto(UUID payoutId, UUID merchantId, long amount, String currency, String status, UUID reserveEntryId,
            Long availableAfter) {}

    @PostMapping("/internal/v1/reservations")
    public ResponseEntity<ReservationDto> reserve(@Valid @RequestBody ReserveRequest r) {
        Outcome outcome = reservations.reserve(r.payoutId(), r.merchantId(), r.amount(), r.currency());
        return switch (outcome) {
            case Outcome.Reserved ok -> ResponseEntity.status(ok.created() ? HttpStatus.CREATED : HttpStatus.OK)
                    .body(toDto(ok.reservation(), ok.created() ? ok.availableAfter() : null));
            case Outcome.InsufficientBalance x -> throw ApiException.unprocessable("insufficient_balance",
                    "Available balance is lower than the payout amount.");
            case Outcome.MerchantFrozen x -> throw ApiException.unprocessable("merchant_frozen", "The merchant's funds are frozen.");
        };
    }

    @PostMapping("/internal/v1/reservations/{payoutId}/release")
    public ReservationDto release(@PathVariable UUID payoutId) {
        return transition(() -> reservations.release(payoutId));
    }

    @PostMapping("/internal/v1/reservations/{payoutId}/settle")
    public ReservationDto settle(@PathVariable UUID payoutId) {
        return transition(() -> reservations.settle(payoutId));
    }

    @GetMapping("/internal/v1/balances/{merchantId}")
    public Map<String, Object> internalBalances(@PathVariable UUID merchantId) {
        List<AccountBalance> list = balances.balances(merchantId);
        if (list.isEmpty()) throw ApiException.notFound("no_ledger_accounts", "No ledger accounts for this merchant yet.");
        return Map.of(
                "merchant_id", merchantId,
                "computed_at", clock.instant(),
                "balances", list.stream().map(b -> Map.of("account_type", b.type().code(), "currency", b.currency(),
                        "amount", b.balanceMinor())).toList());
    }

    /** Public: the caller's own balance (tenant from the internal JWT, never from the request). */
    @GetMapping("/v1/balance")
    public Map<String, Object> balance(Caller caller) {
        caller.requireScope("read");
        List<AccountBalance> list = balances.balances(caller.merchantId());
        Instant asOf = clock.instant();
        return Map.of(
                "object", "balance",
                "available", money(list, AccountType.MERCHANT_AVAILABLE),
                "pending", money(list, AccountType.MERCHANT_PENDING),
                "reserved", money(list, AccountType.MERCHANT_RESERVED),
                "as_of", asOf);
    }

    private static List<Map<String, Object>> money(List<AccountBalance> list, AccountType type) {
        return list.stream().filter(b -> b.type() == type)
                .map(b -> Map.<String, Object>of("amount", b.balanceMinor(), "currency", b.currency()))
                .collect(Collectors.toList());
    }

    private static ReservationDto transition(java.util.function.Supplier<Reservation> action) {
        try {
            return toDto(action.get(), null);
        } catch (NoSuchElementException e) {
            throw ApiException.notFound("reservation_not_found", "No reservation for this payout.");
        } catch (ReservationStateException e) {
            throw ApiException.conflict("invalid_reservation_state", e.getMessage());
        }
    }

    private static ReservationDto toDto(Reservation r, Long availableAfter) {
        return new ReservationDto(r.payoutId(), r.merchantId(), r.amountMinor(), r.currency(), r.status(), r.reserveEntryId(),
                availableAfter);
    }
}
