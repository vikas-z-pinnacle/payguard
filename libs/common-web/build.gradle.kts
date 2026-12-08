plugins {
    id("payguard.spring-library")
}

description = "RFC 9457 problem details, request ids, internal-JWT caller identity."

dependencies {
    api("org.springframework.boot:spring-boot-starter-web")
    api("org.springframework.boot:spring-boot-starter-validation")
    api(libs.nimbus.jose.jwt)
    annotationProcessor("org.springframework.boot:spring-boot-configuration-processor")
}
