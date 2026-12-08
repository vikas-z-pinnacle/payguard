plugins {
    id("payguard.spring-service")
}

description = "Signed webhooks: fan-out from payment/payout events, durable 72 h retry schedule, SSRF-safe delivery (ADR-0006, ADR-0013)."

dependencies {
    implementation(project(":libs:common-web"))
    implementation(project(":libs:common-kafka"))
    implementation(project(":libs:common-db"))
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.flywaydb:flyway-core")
    implementation("org.apache.httpcomponents.client5:httpclient5")
    implementation("com.github.ben-manes.caffeine:caffeine")
    runtimeOnly("org.flywaydb:flyway-database-postgresql")
    runtimeOnly("org.postgresql:postgresql")

    testImplementation(libs.wiremock)
    testImplementation("org.springframework.kafka:spring-kafka-test")
}
