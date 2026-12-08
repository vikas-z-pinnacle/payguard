plugins {
    id("payguard.spring-library")
}

description = "Test support: Testcontainers (Postgres with service roles, Redis, Kafka), OpenAPI 3.1 contract validation, JWT/JWS minting."

dependencies {
    api("org.testcontainers:testcontainers")
    api("org.testcontainers:postgresql")
    api("org.testcontainers:kafka")
    api("org.junit.jupiter:junit-jupiter-api")
    api("org.assertj:assertj-core")
    api("com.fasterxml.jackson.core:jackson-databind")
    api("com.fasterxml.jackson.dataformat:jackson-dataformat-yaml")
    api(libs.networknt.json.schema)
    api(libs.nimbus.jose.jwt)
    // Event fixtures and an Avro producer for analytics tests.
    api(project(":libs:events"))
    api(project(":libs:common-db"))
    api("org.apache.kafka:kafka-clients")
    api(libs.confluent.avro.serializer) {
        exclude(group = "org.apache.kafka", module = "kafka-clients")
    }
}
