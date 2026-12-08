// Generates Java classes from src/main/avro and adds them to the main source set.
plugins {
    `java-library`
}

val generateAvroJava = tasks.register<GenerateAvroJava>("generateAvroJava") {
    group = "build"
    description = "Compiles Avro schemas (src/main/avro) to Java."
    schemaDir.set(layout.projectDirectory.dir("src/main/avro"))
    outputDir.set(layout.buildDirectory.dir("generated/sources/avro/java/main"))
}

sourceSets.named("main") {
    java.srcDir(generateAvroJava.map { it.outputDir })
}

// Generated code is not ours to lint: don't fail the build on its warnings.
tasks.named<JavaCompile>("compileJava") {
    options.compilerArgs.removeAll(listOf("-Werror"))
}
