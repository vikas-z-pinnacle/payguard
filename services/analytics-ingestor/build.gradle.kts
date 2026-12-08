plugins {
    id("payguard.spring-service")
}

description = "Kafka -> ClickHouse ingestion: per-partition blocks, replay-safe deduplication, DLT, back-pressure (ADR-0011, ADR-0025)."

dependencies {
    implementation(project(":libs:analytics-core"))
    testImplementation("org.springframework.kafka:spring-kafka-test")
}
