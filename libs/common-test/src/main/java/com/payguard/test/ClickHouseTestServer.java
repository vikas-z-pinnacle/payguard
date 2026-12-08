package com.payguard.test;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

/**
 * One ClickHouse per test JVM with the real migrations (analytics/clickhouse/migrations) and the
 * users the platform creates: {@code ingest} (payguard_ingest), {@code merchant_api}
 * (payguard_merchant_reader, row policies) and {@code ops_api} (payguard_ops_reader).
 * Passwords are {@code <user>_pw}. Tests isolate data by using fresh merchant ids.
 */
public final class ClickHouseTestServer {

    public static final String ADMIN = "admin";

    private static final class Holder {
        @SuppressWarnings("resource")
        static final GenericContainer<?> CONTAINER = new GenericContainer<>(DockerImageName.parse("clickhouse/clickhouse-server:25.8"))
                .withEnv("CLICKHOUSE_USER", ADMIN)
                .withEnv("CLICKHOUSE_PASSWORD", ADMIN)
                .withEnv("CLICKHOUSE_DEFAULT_ACCESS_MANAGEMENT", "1")
                .withExposedPorts(8123)
                .waitingFor(Wait.forHttp("/ping").forPort(8123).withStartupTimeout(Duration.ofMinutes(2)));

        static {
            CONTAINER.start();
            migrate();
        }
    }

    private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    private ClickHouseTestServer() {}

    public static GenericContainer<?> container() {
        return Holder.CONTAINER;
    }

    public static String url() {
        GenericContainer<?> c = container();
        return "http://" + c.getHost() + ":" + c.getMappedPort(8123);
    }

    /** Runs one statement as admin and returns the TSV result, trimmed. */
    public static String query(String sql) {
        return run(ADMIN, ADMIN, sql);
    }

    public static String queryAs(String user, String sql) {
        return run(user, user + "_pw", sql);
    }

    private static String run(String user, String password, String sql) {
        String uri = url() + "/?user=" + URLEncoder.encode(user, StandardCharsets.UTF_8)
                + "&password=" + URLEncoder.encode(password, StandardCharsets.UTF_8);
        try {
            HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(URI.create(uri))
                    .POST(HttpRequest.BodyPublishers.ofString(sql)).build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw new IllegalStateException("ClickHouse " + response.statusCode() + ": " + response.body() + "\nSQL: " + sql);
            }
            return response.body().trim();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static void migrate() {
        Path dir = Containers.repoRoot().resolve("analytics/clickhouse/migrations");
        try (Stream<Path> files = Files.list(dir)) {
            for (Path file : files.filter(f -> f.getFileName().toString().endsWith(".sql")).sorted().toList()) {
                for (String statement : statements(Files.readString(file))) query(statement);
            }
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        for (String statement : List.of(
                "CREATE USER IF NOT EXISTS ingest IDENTIFIED BY 'ingest_pw' DEFAULT ROLE payguard_ingest",
                "GRANT payguard_ingest TO ingest",
                "SET DEFAULT ROLE payguard_ingest TO ingest",
                "CREATE USER IF NOT EXISTS merchant_api IDENTIFIED BY 'merchant_api_pw'",
                "GRANT payguard_merchant_reader TO merchant_api",
                "SET DEFAULT ROLE payguard_merchant_reader TO merchant_api",
                "CREATE USER IF NOT EXISTS ops_api IDENTIFIED BY 'ops_api_pw'",
                "GRANT payguard_ops_reader TO ops_api",
                "SET DEFAULT ROLE payguard_ops_reader TO ops_api")) {
            query(statement);
        }
    }

    /** Splits a migration file into statements (comments removed first: they may contain ';'). */
    static List<String> statements(String sql) {
        StringBuilder stripped = new StringBuilder();
        for (String line : sql.split("\n")) {
            int comment = line.indexOf("--");
            stripped.append(comment >= 0 ? line.substring(0, comment) : line).append('\n');
        }
        List<String> out = new ArrayList<>();
        for (String part : stripped.toString().split(";")) {
            if (!part.isBlank()) out.add(part.trim());
        }
        return out;
    }
}
