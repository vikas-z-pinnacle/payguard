package com.payguard.common.web;

import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/** Renders every error as RFC 9457 problem details with a stable {@code code}. Never leaks internals. */
@RestControllerAdvice
public class ProblemHandler {

    private static final Logger log = LoggerFactory.getLogger(ProblemHandler.class);
    public static final MediaType PROBLEM_JSON = MediaType.valueOf("application/problem+json");

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<Map<String, Object>> handle(ApiException e, HttpServletRequest request) {
        return problem(e.status(), e.code(), e.title(), e.getMessage(), request, e.retryable(), e.retryAfterSeconds(), null);
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, Object>> handle(MethodArgumentNotValidException e, HttpServletRequest request) {
        List<Map<String, String>> errors = e.getBindingResult().getFieldErrors().stream()
                .map(f -> Map.of("field", toSnakeCase(f.getField()), "code", String.valueOf(f.getCode()).toLowerCase(),
                        "message", String.valueOf(f.getDefaultMessage())))
                .toList();
        return problem(HttpStatus.BAD_REQUEST, "validation_failed", "Invalid request", "One or more fields are invalid.",
                request, false, null, errors);
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class})
    public ResponseEntity<Map<String, Object>> handleUnreadable(Exception e, HttpServletRequest request) {
        return problem(HttpStatus.BAD_REQUEST, "malformed_request", "Invalid request",
                "The request body or a parameter could not be parsed.", request, false, null, null);
    }

    @ExceptionHandler(MissingRequestHeaderException.class)
    public ResponseEntity<Map<String, Object>> handle(MissingRequestHeaderException e, HttpServletRequest request) {
        String code = "Idempotency-Key".equalsIgnoreCase(e.getHeaderName()) ? "idempotency_key_required" : "missing_header";
        return problem(HttpStatus.BAD_REQUEST, code, "Invalid request", "Missing header " + e.getHeaderName() + ".",
                request, false, null, null);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handleUnexpected(Exception e, HttpServletRequest request) {
        log.error("Unhandled error on {} {}", request.getMethod(), request.getRequestURI(), e);
        return problem(HttpStatus.INTERNAL_SERVER_ERROR, "internal_error", "Internal error",
                "Something went wrong. Retrying with the same Idempotency-Key is safe.", request, true, null, null);
    }

    static ResponseEntity<Map<String, Object>> problem(HttpStatus status, String code, String title, String detail,
            HttpServletRequest request, boolean retryable, Integer retryAfter, List<Map<String, String>> errors) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", "https://docs.payguard.example/errors/" + code);
        body.put("title", title);
        body.put("status", status.value());
        body.put("detail", detail);
        body.put("instance", request.getRequestURI());
        body.put("code", code);
        body.put("request_id", MDC.get(RequestIdFilter.MDC_KEY));
        body.put("retryable", retryable);
        if (errors != null) body.put("errors", errors);
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(status).contentType(PROBLEM_JSON);
        if (retryAfter != null) builder.header(HttpHeaders.RETRY_AFTER, retryAfter.toString());
        return builder.body(body);
    }

    private static String toSnakeCase(String field) {
        return field.replaceAll("([a-z0-9])([A-Z])", "$1_$2").toLowerCase();
    }
}
