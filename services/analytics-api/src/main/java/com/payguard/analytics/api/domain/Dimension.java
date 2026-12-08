package com.payguard.analytics.api.domain;

import java.util.Arrays;

/** Breakdown dimensions. {@code column} is an allow-listed identifier, never user text. */
public enum Dimension {
    IP_COUNTRY("ip_country"),
    CARD_BRAND("card_brand"),
    DEVICE_TYPE("device_type"),
    DECLINE_CODE("decline_code");

    private final String column;

    Dimension(String column) {
        this.column = column;
    }

    public String column() {
        return column;
    }

    public static Dimension parse(String value) {
        return Arrays.stream(values()).filter(d -> d.column.equals(value)).findFirst()
                .orElseThrow(() -> AnalyticsException.invalid("invalid_dimension", "Unknown dimension '" + value + "'."));
    }
}
