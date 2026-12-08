plugins {
    id("payguard.spring-service")
}

description = "Double-entry, append-only, event-sourced ledger (ADR-0010)."

dependencies {
    implementation(project(":libs:common-web"))
    implementation(project(":libs:common-kafka"))
    implementation(project(":libs:common-db"))
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.flywaydb:flyway-core")
    runtimeOnly("org.flywaydb:flyway-database-postgresql")
    runtimeOnly("org.postgresql:postgresql")
}
