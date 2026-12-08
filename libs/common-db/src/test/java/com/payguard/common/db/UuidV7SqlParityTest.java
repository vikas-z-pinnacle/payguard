package com.payguard.common.db;

import static org.assertj.core.api.Assertions.assertThat;

import com.payguard.test.Containers;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * The Java and SQL implementations of the UUIDv7 helpers must agree bit for bit: the ledger
 * and notification-service rely on Java computing the same deterministic ids the database
 * CHECK constraints recompute (ADR-0022 §3).
 */
class UuidV7SqlParityTest {

    private static Connection db;

    @BeforeAll
    static void loadSqlFunctions() throws Exception {
        PostgreSQLContainer<?> pg = Containers.postgres();
        db = DriverManager.getConnection(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
        String sql = Files.readString(Containers.repoRoot()
                .resolve("libs/common-db/src/main/resources/db/common/V0_1__uuidv7_partitioning_and_tenancy.sql"));
        try (Statement s = db.createStatement()) {
            s.execute("DROP SCHEMA IF EXISTS parity CASCADE; CREATE SCHEMA parity; SET search_path = parity;");
            s.execute(sql);
        }
    }

    @Test
    void derivedIdsAreIdenticalInJavaAndSql() throws Exception {
        Clock clock = Clock.systemUTC();
        try (PreparedStatement ps = db.prepareStatement("SELECT parity.uuidv7_derived(?::uuid, ?)")) {
            for (int i = 0; i < 500; i++) {
                UUID source = UuidV7.generate(clock);
                String discriminator = switch (i % 4) {
                    case 0 -> "capture";
                    case 1 -> "refund";
                    case 2 -> UUID.randomUUID().toString();        // webhook endpoint id
                    default -> "payout_reserve:" + i;
                };
                ps.setString(1, source.toString());
                ps.setString(2, discriminator);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    assertThat(UuidV7.derived(source, discriminator))
                            .as("source=%s discriminator=%s", source, discriminator)
                            .isEqualTo(rs.getObject(1, UUID.class));
                }
            }
        }
    }

    @Test
    void floorAndTimestampAgreeWithSql() throws Exception {
        try (PreparedStatement ps = db.prepareStatement("SELECT parity.uuidv7_floor(?::timestamptz), parity.uuidv7_timestamp(?::uuid)")) {
            for (int i = 0; i < 100; i++) {
                Instant instant = Instant.ofEpochMilli(ThreadLocalRandom.current().nextLong(1_600_000_000_000L, 2_000_000_000_000L));
                UUID id = UuidV7.generate(Clock.fixed(instant, ZoneOffset.UTC));
                ps.setString(1, instant.toString());
                ps.setString(2, id.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    assertThat(UuidV7.floor(instant)).isEqualTo(rs.getObject(1, UUID.class));
                    assertThat(UuidV7.timestamp(id)).isEqualTo(rs.getTimestamp(2).toInstant());
                }
            }
        }
    }

    @Test
    void generatedIdsAreVersion7AndTimeOrdered() {
        Instant t = Instant.parse("2026-12-05T10:00:00Z");
        UUID earlier = UuidV7.generate(Clock.fixed(t, ZoneOffset.UTC));
        UUID later = UuidV7.generate(Clock.fixed(t.plusMillis(1), ZoneOffset.UTC));
        assertThat(earlier.version()).isEqualTo(7);
        assertThat(earlier.variant()).isEqualTo(2);
        assertThat(earlier.compareTo(later)).isNegative();
        assertThat(UuidV7.timestamp(earlier)).isEqualTo(t);
    }

    @Test
    void apiIdsRoundTripAndRejectGarbage() {
        UUID id = UuidV7.generate(Clock.systemUTC());
        String encoded = ApiIds.encode(ApiIds.PAYMENT, id);
        assertThat(encoded).matches("pay_[0-9a-f]{32}");
        assertThat(ApiIds.decode(ApiIds.PAYMENT, encoded)).contains(id);
        assertThat(ApiIds.decode(ApiIds.REFUND, encoded)).isEmpty();
        assertThat(ApiIds.decode(ApiIds.PAYMENT, "pay_../../etc")).isEmpty();
    }
}
