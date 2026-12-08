package com.payguard.ledger;

import com.payguard.test.Containers;
import com.payguard.test.TestKeys;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.UUID;
import org.springframework.test.context.DynamicPropertyRegistry;

/** Wiring for ledger integration tests against the shared PostgreSQL container. */
final class LedgerTestSupport {

    private LedgerTestSupport() {}

    static void database(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", () -> Containers.jdbcUrl("ledger"));
        r.add("payguard.schema-registry.url", () -> "mock://ledger-tests");
        r.add("payguard.schema-registry.auto-register", () -> "true");
        r.add("payguard.internal-auth.public-key-pem", () -> TestKeys.publicKeyPem(TestKeys.GATEWAY));
    }

    /** Count outbox events for an aggregate, read as the owner (the app role can't read the outbox). */
    static int outboxEvents(UUID aggregateId, String eventType) throws Exception {
        try (Connection c = DriverManager.getConnection(Containers.jdbcUrl("ledger"), "ledger_owner", "ledger_owner");
             PreparedStatement ps = c.prepareStatement("SELECT count(*) FROM outbox WHERE aggregate_id = ? AND event_type = ?")) {
            ps.setObject(1, aggregateId);
            ps.setString(2, eventType);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }
}
