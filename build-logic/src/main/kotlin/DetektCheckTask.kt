import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations

/**
 * Runs syntax-only detekt across the whole repository in a single JVM via `detekt-cli`.
 *
 * Keeps detekt's complexity, sizing, naming, and empty/swallowed-exception guardrails without
 * booting dozens of process-isolated Kotlin Analysis API sessions per QA cycle.
 */
@CacheableTask
abstract class DetektCheckTask @Inject constructor(
    private val execOperations: ExecOperations,
) : DefaultTask() {
    @get:Classpath
    abstract val detekt: ConfigurableFileCollection

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val configFile: RegularFileProperty

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    @get:Input
    abstract val inputDirs: ListProperty<String>

    @get:Internal
    abstract val repoRoot: DirectoryProperty

    @get:OutputFile
    abstract val reportFile: RegularFileProperty

    @TaskAction
    fun check() {
        val output = reportFile.get().asFile.apply { parentFile.mkdirs() }
        val dirs = inputDirs.get()
        if (dirs.isEmpty()) {
            output.writeText("")
            return
        }
        val root = repoRoot.get().asFile
        execOperations.javaexec {
            classpath = detekt
            mainClass.set("dev.detekt.cli.Main")
            workingDir = root
            jvmArgs("--add-opens=java.base/java.lang=ALL-UNNAMED")
            args(
                "--build-upon-default-config",
                "--parallel",
                "--config",
                configFile.get().asFile.absolutePath,
                "--base-path",
                root.absolutePath,
                "--report",
                "md:${output.absolutePath}",
            )
            dirs.forEach { dir ->
                args("--input", dir)
            }
        }
        if (!output.exists()) {
            output.writeText("")
        }
    }
}
