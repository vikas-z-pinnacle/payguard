plugins {
    id("payguard.java-conventions")
    id("payguard.avro-conventions")
}

description = "Kafka event contracts: Avro schemas and generated Java classes."

dependencies {
    api(libs.avro)
}
