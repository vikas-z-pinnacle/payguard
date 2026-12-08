// Shared Java settings for every PayGuard module.
plugins {
    `java-library`
    id("com.github.spotbugs")
}

val catalog = extensions.getByType<VersionCatalogsExtension>().named("libs")

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(catalog.findVersion("java").get().requiredVersion))
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release.set(21)
    options.compilerArgs.addAll(listOf("-parameters", "-Xlint:all,-processing,-serial", "-Werror"))
}

dependencies {
    testImplementation(platform(catalog.findLibrary("junit-bom").get()))
    testImplementation(catalog.findLibrary("junit-jupiter").get())
    testImplementation(catalog.findLibrary("assertj").get())
    testRuntimeOnly(catalog.findLibrary("junit-platform-launcher").get())
}

val repoRoot: String = rootProject.projectDir.absolutePath

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    // Tests locate shared files (bootstrap SQL, contracts) from the repository root.
    systemProperty("payguard.repoRoot", repoRoot)
}

// Static analysis: SpotBugs on production code, part of `check` (so `./gradlew build` and CI fail on findings).
// Medium confidence and above; justified exceptions live in config/spotbugs/exclude.xml, each with a reason.
spotbugs {
    effort.set(com.github.spotbugs.snom.Effort.DEFAULT)
    reportLevel.set(com.github.spotbugs.snom.Confidence.MEDIUM)
    val exclusions = rootProject.file("config/spotbugs/exclude.xml")
    if (exclusions.exists()) excludeFilter.set(exclusions)
}
tasks.named("spotbugsTest") { enabled = false }
tasks.withType<com.github.spotbugs.snom.SpotBugsTask>().configureEach {
    reports.create("html") { required.set(true) }
}
