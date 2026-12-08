package com.payguard.analytics.api.adapter.in.web;

import com.payguard.analytics.api.domain.AnalyticsException;
import com.payguard.common.web.ApiException;
import com.payguard.common.web.ProblemHandler;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Maps domain failures to RFC 9457 problems (handlers return the response; see PaymentErrors). */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class AnalyticsErrors {

    private final ProblemHandler problems = new ProblemHandler();

    @ExceptionHandler(AnalyticsException.class)
    public ResponseEntity<Map<String, Object>> analytics(AnalyticsException e, HttpServletRequest request) {
        ApiException api = switch (e.kind()) {
            case INVALID -> ApiException.badRequest(e.code(), e.getMessage());
            case FORBIDDEN -> ApiException.forbidden(e.code(), e.getMessage());
            case BUSY -> new ApiException(HttpStatus.SERVICE_UNAVAILABLE, e.code(), "Service unavailable", e.getMessage(), true, 1);
        };
        return problems.handle(api, request);
    }

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<Map<String, Object>> api(ApiException e, HttpServletRequest request) {
        return problems.handle(e, request);
    }
}
