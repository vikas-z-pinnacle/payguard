package com.payguard.common.db;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;

/**
 * UUIDv7 helpers (RFC 9562). Time-ordered ids let tables be range-partitioned by id (ADR-0022).
 * {@link #derived(UUID, String)} must stay byte-identical to the SQL function
 * {@code uuidv7_derived} in db/common/V0_1 (verified by UuidV7SqlParityTest).
 */
public final class UuidV7 {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final HexFormat HEX = HexFormat.of();

    private UuidV7() {}

    /** A new random UUIDv7 using the clock's current millisecond. */
    public static UUID generate(Clock clock) {
        byte[] b = new byte[16];
        RANDOM.nextBytes(b);
        long ms = clock.millis();
        for (int i = 0; i < 6; i++) {
            b[i] = (byte) (ms >>> (40 - 8 * i));
        }
        b[6] = (byte) ((b[6] & 0x0F) | 0x70);   // version 7
        b[8] = (byte) ((b[8] & 0x3F) | 0x80);   // RFC 4122 variant
        ByteBuffer buf = ByteBuffer.wrap(b);
        return new UUID(buf.getLong(), buf.getLong());
    }

    /** Millisecond timestamp embedded in a UUIDv7. */
    public static Instant timestamp(UUID id) {
        return Instant.ofEpochMilli(id.getMostSignificantBits() >>> 16);
    }

    /**
     * Deterministic UUIDv7: timestamp of {@code timeSource}, remaining bits from
     * md5(timeSource + ":" + discriminator). Same inputs, same id: replays collide on the primary key.
     */
    public static UUID derived(UUID timeSource, String discriminator) {
        String h = md5Hex(timeSource.toString() + ":" + discriminator);
        String ts = timeSource.toString().replace("-", "").substring(0, 12);
        char variant = "89ab".charAt(Character.digit(h.charAt(3), 16) % 4);
        String hex = ts + '7' + h.substring(0, 3) + variant + h.substring(4, 19);
        return fromHex(hex);
    }

    /** Smallest UUID whose UUIDv7 timestamp is >= instant (partition bound; matches uuidv7_floor). */
    public static UUID floor(Instant instant) {
        return new UUID(instant.toEpochMilli() << 16, 0L);
    }

    static UUID fromHex(String hex32) {
        return new UUID(Long.parseUnsignedLong(hex32.substring(0, 16), 16), Long.parseUnsignedLong(hex32.substring(16, 32), 16));
    }

    private static String md5Hex(String value) {
        try {
            return HEX.formatHex(MessageDigest.getInstance("MD5").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("MD5 not available", e);
        }
    }
}
