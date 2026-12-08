plugins {
    `kotlin-dsl`
}

// Compile build logic for Java 21 regardless of which JDK launches Gradle.
kotlin {
    jvmToolchain(21)
}

dependencies {
    // Used by the GenerateAvroJava task (Avro schema → Java classes).
    implementation(libs.avro.compiler)
    // Lets convention plugins apply the Spring Boot plugin by id.
    implementation(libs.spring.boot.gradle.plugin)
    // Static analysis (SpotBugs) in every Java module's `check`.
    implementation(libs.spotbugs.gradle.plugin)
}
