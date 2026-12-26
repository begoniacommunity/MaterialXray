import dev.detekt.cli.CliRunner
import java.io.File
import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileType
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
import org.gradle.work.ChangeType
import org.gradle.work.Incremental
import org.gradle.work.InputChanges
import org.gradle.workers.WorkAction
import org.gradle.workers.WorkParameters
import org.gradle.workers.WorkerExecutor

internal interface DetektWorkParameters : WorkParameters {
    val args: ListProperty<String>
    val reportFile: RegularFileProperty
}

internal abstract class DetektWorkAction : WorkAction<DetektWorkParameters> {
    override fun execute() {
        val output = parameters.reportFile.get().asFile.apply { parentFile.mkdirs() }
        val stdout = StringBuilder()
        val stderr = StringBuilder()
        val result = CliRunner().run(parameters.args.get().toTypedArray(), stdout, stderr)
        if (stdout.isNotEmpty()) {
            print(stdout.toString())
        }
        if (stderr.isNotEmpty()) {
            System.err.print(stderr.toString())
        }
        if (!output.exists()) {
            output.writeText("")
        }
        val error = result.error
        if (error != null) {
            throw GradleException(error.message ?: "Detekt analysis failed", error)
        }
    }
}

/**
 * Runs syntax-only detekt inside an isolated Gradle worker via `CliRunner`.
 *
 * Uses [InputChanges] so incremental edits only re-check modified or added files while edits to
 * `detekt.yml`, module input directories, or the detekt classpath still trigger a full scan.
 */
@CacheableTask
abstract class DetektCheckTask @Inject constructor(
    private val workerExecutor: WorkerExecutor,
) : DefaultTask() {
    @get:Classpath
    abstract val detekt: ConfigurableFileCollection

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val configFile: RegularFileProperty

    @get:Incremental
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
    fun check(inputChanges: InputChanges) {
        val output = reportFile.get().asFile.apply { parentFile.mkdirs() }
        val root = repoRoot.get().asFile
        val inputs = if (inputChanges.isIncremental) {
            inputChanges.getFileChanges(sources)
                .filter { it.fileType == FileType.FILE && it.changeType != ChangeType.REMOVED }
                .map { it.file.absolutePath }
                .sorted()
        } else {
            inputDirs.get().map { dir -> root.resolve(dir).absolutePath }
        }

        if (inputs.isEmpty()) {
            output.writeText("")
            return
        }

        val cliArgs = buildList {
            add("--build-upon-default-config")
            add("--parallel")
            add("--config")
            add(configFile.get().asFile.absolutePath)
            add("--base-path")
            add(root.absolutePath)
            add("--report")
            add("md:${output.absolutePath}")
            inputs.forEach { input ->
                add("--input")
                add(input)
            }
        }

        workerExecutor.processIsolation {
            classpath.from(detekt)
            forkOptions {
                maxHeapSize = "1g"
                jvmArgs("--add-opens=java.base/java.lang=ALL-UNNAMED")
            }
        }.submit(DetektWorkAction::class.java) {
            args.set(cliArgs)
            reportFile.set(this@DetektCheckTask.reportFile)
        }
    }
}
