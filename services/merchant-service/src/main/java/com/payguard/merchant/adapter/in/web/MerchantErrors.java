package com.payguard.merchant.adapter.in.web;

import com.payguard.common.web.ApiException;
import com.payguard.common.web.ProblemHandler;
import com.payguard.merchant.domain.MerchantTypes.DomainException;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import java.util.Set;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Domain failures as RFC 9457 problems; handlers return the response (see PaymentErrors). */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class MerchantErrors {

    private static final Set<String> FORBIDDEN = Set.of("forbidden", "tenant_mismatch", "tenant_required", "dashboard_session_required");
    private static final Set<String> CONFLICT = Set.of("invalid_status_transition", "merchant_closed");

    private final ProblemHandler problems = new ProblemHandler();

    @ExceptionHandler(DomainException.class)
    public ResponseEntity<Map<String, Object>> domain(DomainException e, HttpServletRequest request) {
        String code = e.code();
        HttpStatus status = code.endsWith("_not_found") ? HttpStatus.NOT_FOUND
                : FORBIDDEN.contains(code) ? HttpStatus.FORBIDDEN
                : code.equals("version_mismatch") ? HttpStatus.PRECONDITION_FAILED
                : code.equals("if_match_required") ? HttpStatus.PRECONDITION_REQUIRED
                : CONFLICT.contains(code) ? HttpStatus.CONFLICT
                : HttpStatus.BAD_REQUEST;
        return problems.handle(new ApiException(status, code, status.getReasonPhrase(), e.getMessage(), false, null), request);
    }

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<Map<String, Object>> api(ApiException e, HttpServletRequest request) {
        return problems.handle(e, request);
    }
}
