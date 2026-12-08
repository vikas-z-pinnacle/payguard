package com.payguard.analytics.api.application;

import com.payguard.analytics.api.application.AnalyticsPorts.Cursor;
import com.payguard.analytics.api.domain.AnalyticsException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;

/** Opaque keyset cursors: base64url("<created_at epoch ms>:<payment uuid>"). */
public final class Cursors {

    private Cursors() {}

    public static String encode(Cursor cursor) {
        String raw = cursor.createdAt().toEpochMilli() + ":" + cursor.paymentId();
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    public static Cursor decode(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            String raw = new String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8);
            int colon = raw.indexOf(':');
            return new Cursor(Instant.ofEpochMilli(Long.parseLong(raw.substring(0, colon))), UUID.fromString(raw.substring(colon + 1)));
        } catch (RuntimeException e) {
            throw AnalyticsException.invalid("invalid_cursor", "The cursor is not valid; start again without it.");
        }
    }
}
