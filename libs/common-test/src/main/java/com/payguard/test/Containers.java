package com.payguard.test;

import java.nio.file.Path;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/**
 * Shared, lazily started containers (one per JVM). PostgreSQL runs the same bootstrap as
 * docker-compose (databases + owner/app roles), so tests exercise real grants and RLS.
 */
public final class Containers {

    private Containers() {}

    public static Path repoRoot() {
        String root = System.getProperty("payguard.repoRoot");
        if (root == null) throw new IllegalStateException("System property payguard.repoRoot is not set (set by the Gradle build)");
        return Path.of(root);
    }

    private static final class PostgresHolder {
        static final PostgreSQLContainer<?> INSTANCE = start();

        private static PostgreSQLContainer<?> start() {
            PostgreSQLContainer<?> pg = new PostgreSQLContainer<>(DockerImageName.parse("postgres:17-alpine"))
                    .withCopyFileToContainer(
                            MountableFile.forHostPath(repoRoot().resolve("deploy/compose/postgres/00-bootstrap.sql")),
                            "/docker-entrypoint-initdb.d/00-bootstrap.sql")
                    .withCommand("postgres", "-c", "wal_level=logical", "-c", "max_connections=200");
            pg.start();
            return pg;
        }
    }

    private static final class RedisHolder {
        @SuppressWarnings("resource")
        static final GenericContainer<?> INSTANCE = new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
                .withExposedPorts(6379);
        static {
            INSTANCE.start();
        }
    }

    private static final class KafkaHolder {
        static final KafkaContainer INSTANCE = new KafkaContainer(DockerImageName.parse("apache/kafka:3.9.1"));
        static {
            INSTANCE.start();
        }
    }

    public static PostgreSQLContainer<?> postgres() {
        return PostgresHolder.INSTANCE;
    }

    /** JDBC URL of one service database on the shared container (payments, ledger, ...). */
    public static String jdbcUrl(String database) {
        PostgreSQLContainer<?> pg = postgres();
        return "jdbc:postgresql://" + pg.getHost() + ":" + pg.getMappedPort(5432) + "/" + database;
    }

    public static GenericContainer<?> redis() {
        return RedisHolder.INSTANCE;
    }

    public static KafkaContainer kafka() {
        return KafkaHolder.INSTANCE;
    }
}
