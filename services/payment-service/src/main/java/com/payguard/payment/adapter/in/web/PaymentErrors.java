package com.payguard.payment.adapter.in.web;

import com.payguard.common.web.ApiException;
import com.payguard.common.web.ProblemHandler;
import com.payguard.payment.application.CreatePaymentService.IdempotencyConflict;
import com.payguard.payment.application.PaymentPorts.ConcurrentUpdateException;
import com.payguard.payment.application.PaymentPorts.InvalidCardMetadataException;
import com.payguard.payment.domain.PaymentTypes.DomainException;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Translates domain/application exceptions to RFC 9457 problems. Handlers return the response
 * themselves: an exception thrown from an @ExceptionHandler is not handled again by Spring.
 */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class PaymentErrors {

    /** Invalid state for the operation: 409. */
    private static final Set<String> CONFLICTS = Set.of("payment_not_capturable", "payment_not_cancelable", "payment_not_refundable",
            "payment_not_reversible", "invalid_state_transition", "payout_not_cancelable", "payment_authorized_required", "review_already_decided");

    /** Not allowed for this merchant: 403. */
    private static final Set<String> FORBIDDEN = Set.of("merchant_not_active", "payouts_disabled");

    private final ProblemHandler problems = new ProblemHandler();

    @ExceptionHandler(DomainException.class)
    public ResponseEntity<Map<String, Object>> domain(DomainException e, HttpServletRequest request) {
        HttpStatus status = CONFLICTS.contains(e.code()) ? HttpStatus.CONFLICT
                : FORBIDDEN.contains(e.code()) ? HttpStatus.FORBIDDEN
                : HttpStatus.UNPROCESSABLE_ENTITY;
        return problems.handle(new ApiException(status, e.code(), status.getReasonPhrase(), e.getMessage(), false, null), request);
    }

    @ExceptionHandler(IdempotencyConflict.class)
    public ResponseEntity<Map<String, Object>> idempotency(IdempotencyConflict e, HttpServletRequest request) {
        return problems.handle(e.inProgress
                ? ApiException.inProgress("A request with this Idempotency-Key is still being processed.")
                : ApiException.unprocessable("idempotency_key_reused", "This Idempotency-Key was used with a different request."), request);
    }

    @ExceptionHandler(InvalidCardMetadataException.class)
    public ResponseEntity<Map<String, Object>> card(InvalidCardMetadataException e, HttpServletRequest request) {
        return problems.handle(ApiException.unprocessable("card_metadata_invalid",
                "The card token metadata is invalid: " + e.getMessage() + "."), request);
    }

    @ExceptionHandler(NoSuchElementException.class)
    public ResponseEntity<Map<String, Object>> notFound(NoSuchElementException e, HttpServletRequest request) {
        return problems.handle(ApiException.notFound("resource_not_found", "No such resource."), request);
    }

    @ExceptionHandler(ConcurrentUpdateException.class)
    public ResponseEntity<Map<String, Object>> concurrent(ConcurrentUpdateException e, HttpServletRequest request) {
        return problems.handle(new ApiException(HttpStatus.CONFLICT, "concurrent_update", "Conflict",
                "The resource changed while processing; retry with the same Idempotency-Key.", true, 1), request);
    }
}
