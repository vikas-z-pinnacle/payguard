plugins {
    id("payguard.spring-service")
}

description = "Merchants, members, API keys (HMAC secrets), webhook endpoints and bank accounts; source of merchant state events."

dependencies {
    implementation(project(":libs:common-web"))
    implementation(project(":libs:common-kafka"))
    implementation(project(":libs:common-db"))
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.flywaydb:flyway-core")
    runtimeOnly("org.flywaydb:flyway-database-postgresql")
    runtimeOnly("org.postgresql:postgresql")
}

dependencies {
    // AWS KMS envelope encryption (KmsKeyring). The small URL-connection HTTP client instead of Netty/Apache.
    implementation(platform("software.amazon.awssdk:bom:2.29.52"))
    implementation("software.amazon.awssdk:kms") {
        exclude(group = "software.amazon.awssdk", module = "netty-nio-client")
        exclude(group = "software.amazon.awssdk", module = "apache-client")
    }
    implementation("software.amazon.awssdk:url-connection-client")
}
