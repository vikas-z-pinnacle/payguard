plugins {
    id("payguard.spring-library")
}

description = "Avro (Confluent wire format) serialisation and the transactional outbox writer."

dependencies {
    api(project(":libs:events"))
    api(project(":libs:common-db"))
    api("org.springframework.kafka:spring-kafka")
    // Confluent 7.9.x is built on Apache Kafka 3.9; use Spring Boot's managed kafka-clients
    // instead of Confluent's "-ccs" fork so every service has exactly one Kafka client version.
    api(libs.confluent.avro.serializer) {
        exclude(group = "org.apache.kafka", module = "kafka-clients")
    }
    implementation("com.fasterxml.jackson.core:jackson-databind")
    api("org.springframework.boot:spring-boot-actuator")   // OutboxSchemaReadiness is a HealthIndicator
}

// Pre-deploy schema registration with compatibility enforcement (ADR-0007), used by .github/workflows/cd.yml.
tasks.register<JavaExec>("registerSchemas") {
    group = "deployment"
    description = "Registers all event schemas in the schema registry (-PschemaRegistryUrl=...)."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.payguard.common.kafka.SchemaRegistration")
    args(providers.gradleProperty("schemaRegistryUrl").getOrElse("http://localhost:8081"))
}
