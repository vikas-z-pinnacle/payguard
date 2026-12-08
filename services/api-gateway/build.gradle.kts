plugins {
    id("payguard.spring-service")
}

description = "Edge: HMAC API auth, OIDC BFF for the dashboard, internal JWT minting, rate limiting, load shedding, streaming proxy (ADR-0013, ADR-0016, ADR-0026)."

dependencies {
    implementation(project(":libs:common-web"))
    implementation(project(":libs:common-kafka"))
    implementation("org.springframework.boot:spring-boot-starter-security")
    implementation("org.springframework.boot:spring-boot-starter-oauth2-client")
    implementation("org.springframework.boot:spring-boot-starter-data-redis")
    implementation("org.springframework.session:spring-session-data-redis")
    implementation("com.github.ben-manes.caffeine:caffeine")
    implementation(libs.nimbus.jose.jwt)

    testImplementation(libs.wiremock)
    testImplementation("org.springframework.security:spring-security-test")
}

// The token bucket Lua script verified in Phase 2 is the single source.
tasks.named<ProcessResources>("processResources") {
    from(rootProject.file("contracts/redis/lua")) { into("lua") }
}
