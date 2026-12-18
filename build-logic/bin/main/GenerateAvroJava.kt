import org.apache.avro.Schema
import org.apache.avro.compiler.specific.SpecificCompiler
import org.apache.avro.generic.GenericData
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.io.File

/**
 * Compiles every .avsc file under [schemaDir] into Java classes in [outputDir].
 *
 * All files share one Schema.Parser so a schema can reference named types defined
 * in another file. Parse order makes that deterministic:
 *   1. files under `common/` (shared types: envelope, money, enums)
 *   2. files whose name starts with `_` (shared types inside a domain, e.g. `_PaymentDetails`)
 *   3. everything else, alphabetically.
 */
@CacheableTask
abstract class GenerateAvroJava : DefaultTask() {

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val schemaDir: DirectoryProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val root = schemaDir.get().asFile
        val out = outputDir.get().asFile
        out.deleteRecursively()
        out.mkdirs()

        val files = root.walkTopDown()
            .filter { it.isFile && it.extension == "avsc" }
            .sortedWith(
                compareBy<File>(
                    { if (it.relativeTo(root).invariantSeparatorsPath.startsWith("common/")) 0 else 1 },
                    { if (it.name.startsWith("_")) 0 else 1 },
                    { it.relativeTo(root).invariantSeparatorsPath },
                ),
            )
            .toList()

        if (files.isEmpty()) throw GradleException("No .avsc files found in $root")

        val parser = Schema.Parser()
        val schemas = files.map { file ->
            try {
                parser.parse(file)
            } catch (e: Exception) {
                throw GradleException("Invalid Avro schema ${file.relativeTo(root)}: ${e.message}", e)
            }
        }

        schemas.forEach { schema ->
            val compiler = SpecificCompiler(schema)
            compiler.setStringType(GenericData.StringType.String)
            compiler.setFieldVisibility(SpecificCompiler.FieldVisibility.PRIVATE)
            compiler.setOutputCharacterEncoding("UTF-8")
            compiler.compileToDestination(null, out)
        }

        logger.lifecycle("Compiled ${files.size} Avro schema files into $out")
    }
}
