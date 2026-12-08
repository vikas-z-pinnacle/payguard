plugins {
    id("payguard.spring-library")
}

description = "Shared by analytics-ingestor and analytics-api: ClickHouse client setup and flat views of Avro events."

dependencies {
    api(project(":libs:common-kafka"))
    api(libs.clickhouse.client)
}
