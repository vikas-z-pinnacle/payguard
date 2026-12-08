package com.payguard.gateway.api;

import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * The merchant request signature (ADR-0013 §2, public API description):
 * <pre>
 * Authorization: PG1-HMAC-SHA256 keyId=pk_live_..., ts=1733400000, nonce=..., sig=base64(HMAC-SHA256(secret, canonical))
 * canonical = METHOD \n PATH \n SORTED_QUERY \n ts \n nonce \n hex(SHA-256(body))
 * </pre>
 * SORTED_QUERY is the raw query string split on '&amp;', sorted, re-joined with '&amp;' (empty if none).
 * The HMAC key is the UTF-8 bytes of the API secret.
 */
public final class HmacSignature {

    public static final String SCHEME = "PG1-HMAC-SHA256";
    private static final Pattern PART = Pattern.compile("\\s*([a-zA-Z]+)=([^,\\s]+)\\s*");
    private static final Pattern KEY_ID = Pattern.compile("^pk_(live|test)_[0-9A-Za-z]{24}$");
    private static final Pattern NONCE = Pattern.compile("^[A-Za-z0-9-]{16,64}$");

    private HmacSignature() {}

    public record Parsed(String keyId, long timestamp, String nonce, byte[] signature) {}

    /** Empty when the header is absent or malformed (the caller answers 401 without saying why). */
    public static Optional<Parsed> parse(String header) {
        if (header == null || !header.startsWith(SCHEME + " ")) return Optional.empty();
        Map<String, String> parts = new LinkedHashMap<>();
        for (String piece : header.substring(SCHEME.length() + 1).split(",")) {
            Matcher m = PART.matcher(piece);
            if (!m.matches() || parts.put(m.group(1), m.group(2)) != null) return Optional.empty();
        }
        String keyId = parts.get("keyId"), ts = parts.get("ts"), nonce = parts.get("nonce"), sig = parts.get("sig");
        if (keyId == null || ts == null || nonce == null || sig == null || parts.size() != 4) return Optional.empty();
        if (!KEY_ID.matcher(keyId).matches() || !NONCE.matcher(nonce).matches()) return Optional.empty();
        try {
            return Optional.of(new Parsed(keyId, Long.parseLong(ts), nonce, Base64.getDecoder().decode(sig)));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    public static String canonical(String method, String path, String rawQuery, long ts, String nonce, byte[] body) {
        String sortedQuery = rawQuery == null || rawQuery.isEmpty() ? ""
                : String.join("&", Arrays.stream(rawQuery.split("&")).sorted().toList());
        return method + "\n" + path + "\n" + sortedQuery + "\n" + ts + "\n" + nonce + "\n" + HexFormat.of().formatHex(sha256(body));
    }

    public static byte[] sign(String secret, String canonical) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Constant-time comparison. */
    public static boolean verify(String secret, String canonical, byte[] signature) {
        return MessageDigest.isEqual(sign(secret, canonical), signature);
    }

    /** For clients and tests: the full Authorization header value. */
    public static String header(String keyId, String secret, String method, String path, String rawQuery, long ts, String nonce, byte[] body) {
        String sig = Base64.getEncoder().encodeToString(sign(secret, canonical(method, path, rawQuery, ts, nonce, body)));
        return SCHEME + " keyId=" + keyId + ", ts=" + ts + ", nonce=" + nonce + ", sig=" + sig;
    }

    private static byte[] sha256(byte[] body) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(body == null ? new byte[0] : body);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
