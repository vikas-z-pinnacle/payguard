// Spring Boot services: executable jar, shared runtime and test stack.
plugins {
    id("payguard.spring-library")
    id("org.springframework.boot")
}

val catalog = extensions.getByType<VersionCatalogsExtension>().named("libs")
fun lib(alias: String) = catalog.findLibrary(alias).get()

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("io.micrometer:micrometer-registry-prometheus")
    // Distributed tracing (W3C traceparent across HTTP; spans exported over OTLP only when
    // management.otlp.tracing.endpoint is set, i.e. in Kubernetes via the Helm chart).
    implementation("io.micrometer:micrometer-tracing-bridge-otel")
    implementation("io.opentelemetry:opentelemetry-exporter-otlp")

    testImplementation(project(":libs:common-test"))
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.boot:spring-boot-testcontainers")
    testImplementation("org.testcontainers:junit-jupiter")
    testImplementation(lib("archunit"))
}

// OpenAPI specs are the provider/consumer contract: make them available to contract tests.
tasks.named<ProcessResources>("processTestResources") {
    from(rootProject.file("contracts/openapi")) { into("openapi") }
}

val dockerTests = gradle.sharedServices.registerIfAbsent("dockerTests", DockerTestSlot::class) {
    maxParallelUsages.set(1)
}

tasks.withType<Test>().configureEach {
    usesService(dockerTests)
    // Virtual-thread pinning shows up in logs during integration tests (ADR-0016).
    jvmArgs("-Djdk.tracePinnedThreads=short", "-XX:+EnableDynamicAgentLoading")
    maxParallelForks = 1
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

// Stable artifact name for the container build (deploy/docker/service.Dockerfile); no plain jar.
tasks.named<org.springframework.boot.gradle.tasks.bundling.BootJar>("bootJar") {
    archiveFileName.set("${project.name}.jar")
}
tasks.named<Jar>("jar") {
    enabled = false
}
