plugins {
    id("payguard.spring-service")
}

description = "Dashboard analytics read side: ClickHouse queries with tenant isolation, caching, and the SSE live feed (ADR-0011, ADR-0012)."

dependencies {
    implementation(project(":libs:analytics-core"))
    implementation(project(":libs:common-web"))
    implementation("org.springframework.boot:spring-boot-starter-data-redis")
    implementation("com.github.ben-manes.caffeine:caffeine")

    testImplementation("org.springframework.kafka:spring-kafka-test")
}

// The Lua scripts verified in Phase 2 are the single source: package them, don't copy them.
tasks.named<ProcessResources>("processResources") {
    from(rootProject.file("contracts/redis/lua")) { into("lua") }
}
