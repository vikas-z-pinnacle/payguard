package com.payguard.fraud.adapter.in.web;

import com.payguard.common.web.ApiException;
import com.payguard.fraud.application.ScorePaymentService;
import com.payguard.fraud.domain.Rules.Reason;
import com.payguard.fraud.domain.ScoringInput;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/** POST /internal/v1/scores (contracts/openapi/internal/fraud-internal-v1.yaml). JSON is snake_case. */
@RestController
public class ScoreController {

    /** Caller warm-up (ADR-0028 §8): full request path, no velocity write, no published decision. */
    public static final String WARMUP_HEADER = "X-PayGuard-Warmup";

    private final ScorePaymentService service;

    public ScoreController(ScorePaymentService service) {
        this.service = service;
    }

    public record CardDto(@NotBlank String fingerprint, @NotBlank @Pattern(regexp = "^[0-9]{6,8}$") String bin,
            @NotBlank String brand, String country, String funding) {}

    public record PolicyDto(@Min(0) @Max(100) int reviewScore, @Min(0) @Max(100) int declineScore) {}

    public record ScoreRequest(
            @NotNull UUID paymentId,
            @NotNull UUID merchantId,
            @Positive long amount,
            @NotBlank @Pattern(regexp = "^[A-Z]{3}$") String currency,
            @NotNull @Valid CardDto card,
            String customerEmailHash,
            String customerPhoneHash,
            String ipHash,
            String ipCountry,
            String deviceIdHash,
            String deviceType,
            String billingCountry,
            @NotNull @Valid PolicyDto merchantPolicy) {}

    public record ReasonDto(String code, int points, String detail) {}

    public record ScoreResponse(String decision, int score, List<ReasonDto> reasons, boolean degraded, String modelVersion,
            long latencyMicros) {}

    @PostMapping("/internal/v1/scores")
    public ScoreResponse score(@Valid @RequestBody ScoreRequest r,
            @RequestHeader(name = WARMUP_HEADER, defaultValue = "false") boolean warmUp) {
        ScoringInput.Thresholds thresholds;
        try {
            thresholds = new ScoringInput.Thresholds(r.merchantPolicy().reviewScore(), r.merchantPolicy().declineScore());
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("invalid_policy", e.getMessage());
        }
        ScoringInput input = new ScoringInput(r.paymentId(), r.merchantId(), r.amount(), r.currency(),
                new ScoringInput.Card(r.card().fingerprint(), r.card().bin(), r.card().brand(), r.card().country(), r.card().funding()),
                r.customerEmailHash(), r.ipHash(), r.ipCountry(), r.deviceIdHash(), r.deviceType(), r.billingCountry(), thresholds);

        ScorePaymentService.Result result = warmUp ? service.warmUp(input) : service.score(input);
        var a = result.assessment();
        return new ScoreResponse(a.decision().name(), a.score(),
                a.reasons().stream().map(ScoreController::toDto).toList(), a.degraded(), a.modelVersion(), result.latencyMicros());
    }

    private static ReasonDto toDto(Reason r) {
        return new ReasonDto(r.code(), r.points(), r.detail());
    }
}
