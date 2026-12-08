// Shared libraries that use Spring but are not applications.
plugins {
    id("payguard.java-conventions")
}

val catalog = extensions.getByType<VersionCatalogsExtension>().named("libs")

dependencies {
    val bom = platform(catalog.findLibrary("spring-boot-bom").get())
    api(bom)
    annotationProcessor(bom)
    testImplementation(bom)
}
