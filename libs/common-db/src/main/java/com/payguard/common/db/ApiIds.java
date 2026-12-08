package com.payguard.common.db;

import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/** Public ids: {@code <prefix>_<32 lowercase hex>} of the internal UUID, e.g. pay_0193a1b2...; time-ordered like the UUID. */
public final class ApiIds {

    public static final String PAYMENT = "pay";
    public static final String REFUND = "re";
    public static final String PAYOUT = "po";
    public static final String BANK_ACCOUNT = "ba";
    public static final String EVENT = "evt";

    private static final Pattern HEX32 = Pattern.compile("[0-9a-f]{32}");

    private ApiIds() {}

    public static String encode(String prefix, UUID id) {
        return prefix + "_" + id.toString().replace("-", "");
    }

    /** Empty if the value is not a well-formed id with this prefix (callers answer 404, never 500). */
    public static Optional<UUID> decode(String prefix, String value) {
        if (value == null || !value.startsWith(prefix + "_")) return Optional.empty();
        String hex = value.substring(prefix.length() + 1);
        if (!HEX32.matcher(hex).matches()) return Optional.empty();
        return Optional.of(UuidV7.fromHex(hex));
    }
}
