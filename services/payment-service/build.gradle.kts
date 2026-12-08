plugins {
    id("payguard.spring-service")
}

description = "Payment lifecycle: state machine, orchestrated saga, idempotency, outbox (ADR-0003, ADR-0009)."

dependencies {
    implementation(project(":libs:common-web"))
    implementation(project(":libs:common-kafka"))
    implementation(project(":libs:common-db"))
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.springframework.boot:spring-boot-starter-data-redis")
    implementation("org.flywaydb:flyway-core")
    implementation(libs.resilience4j.circuitbreaker)
    runtimeOnly("org.flywaydb:flyway-database-postgresql")
    runtimeOnly("org.postgresql:postgresql")

    testImplementation(libs.wiremock)
}

tasks.named<ProcessResources>("processResources") {
    from(rootProject.file("contracts/redis/lua")) { into("lua") }
}
