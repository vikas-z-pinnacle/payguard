plugins {
    id("payguard.spring-library")
}

description = "UUIDv7 ids, API id encoding, tenant (RLS) session and shared Flyway migrations (db/common)."

dependencies {
    api("org.springframework:spring-jdbc")
    api("org.flywaydb:flyway-core")
    runtimeOnly("org.flywaydb:flyway-database-postgresql")

    testImplementation(project(":libs:common-test"))
    testImplementation("org.testcontainers:postgresql")
    testRuntimeOnly("org.postgresql:postgresql")
}
