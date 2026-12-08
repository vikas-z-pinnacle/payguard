package com.payguard.common.web;

import org.springframework.http.HttpStatus;

/** An error with a stable machine-readable {@code code}, rendered as RFC 9457 problem details. */
public class ApiException extends RuntimeException {

    private final HttpStatus status;
    private final String code;
    private final String title;
    private final boolean retryable;
    private final Integer retryAfterSeconds;

    public ApiException(HttpStatus status, String code, String title, String detail, boolean retryable, Integer retryAfterSeconds) {
        super(detail);
        this.status = status;
        this.code = code;
        this.title = title;
        this.retryable = retryable;
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public static ApiException badRequest(String code, String detail) {
        return new ApiException(HttpStatus.BAD_REQUEST, code, "Invalid request", detail, false, null);
    }

    public static ApiException unauthorized(String detail) {
        return new ApiException(HttpStatus.UNAUTHORIZED, "unauthorized", "Authentication failed", detail, false, null);
    }

    public static ApiException forbidden(String code, String detail) {
        return new ApiException(HttpStatus.FORBIDDEN, code, "Not allowed", detail, false, null);
    }

    public static ApiException notFound(String code, String detail) {
        return new ApiException(HttpStatus.NOT_FOUND, code, "Not found", detail, false, null);
    }

    public static ApiException conflict(String code, String detail) {
        return new ApiException(HttpStatus.CONFLICT, code, "Conflict", detail, false, null);
    }

    public static ApiException inProgress(String detail) {
        return new ApiException(HttpStatus.CONFLICT, "request_in_progress", "Request in progress", detail, true, 1);
    }

    public static ApiException unprocessable(String code, String detail) {
        return new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, code, "Request cannot be processed", detail, false, null);
    }

    public static ApiException unavailable(String code, String detail) {
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, code, "Temporarily unavailable", detail, true, 2);
    }

    public HttpStatus status() { return status; }
    public String code() { return code; }
    public String title() { return title; }
    public boolean retryable() { return retryable; }
    public Integer retryAfterSeconds() { return retryAfterSeconds; }
}
