plugins {
    id("payguard.spring-service")
}

description = "Real-time risk scoring: rules + Redis velocity features + pluggable ML score."

dependencies {
    implementation(project(":libs:common-web"))
    implementation(project(":libs:common-kafka"))
    implementation("org.springframework.boot:spring-boot-starter-data-redis")

    testImplementation("org.springframework.kafka:spring-kafka-test")
}

// The Lua scripts verified in Phase 2 are the single source: package them, don't copy them.
tasks.named<ProcessResources>("processResources") {
    from(rootProject.file("contracts/redis/lua")) { into("lua") }
}
