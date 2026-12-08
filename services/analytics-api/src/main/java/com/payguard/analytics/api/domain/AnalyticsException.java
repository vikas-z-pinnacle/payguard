package com.payguard.analytics.api.domain;

/** Domain-level failures; the web adapter maps {@link Kind} to an HTTP status. */
public class AnalyticsException extends RuntimeException {

    public enum Kind { INVALID, FORBIDDEN, BUSY }

    private final Kind kind;
    private final String code;

    public AnalyticsException(Kind kind, String code, String message) {
        super(message);
        this.kind = kind;
        this.code = code;
    }

    public Kind kind() {
        return kind;
    }

    public String code() {
        return code;
    }

    public static AnalyticsException invalid(String code, String message) {
        return new AnalyticsException(Kind.INVALID, code, message);
    }

    public static AnalyticsException forbidden(String code, String message) {
        return new AnalyticsException(Kind.FORBIDDEN, code, message);
    }
}
