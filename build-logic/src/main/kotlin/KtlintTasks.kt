import java.io.ByteArrayInputStream
import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations

/**
 * Checks Kotlin sources and build scripts in one JVM via `ktlint-cli`.
 *
 * Passing literal relative file paths via `--patterns-from-stdin=` avoids spawning per-source-set
 * workers, avoids Windows's command-line length limit, bypasses ktlint's unescaped glob expansion
 * when the checkout path contains metacharacters (such as `[...]`), and guarantees ktlint checks
 * the exact files Gradle fingerprinted.
 */
@CacheableTask
abstract class KtlintCheckTask @Inject constructor(
    private val execOperations: ExecOperations,
) : DefaultTask() {
    @get:Classpath
    abstract val ktlint: ConfigurableFileCollection

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val editorConfig: RegularFileProperty

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    @get:Internal
    abstract val repoRoot: DirectoryProperty

    @get:OutputFile
    abstract val reportFile: RegularFileProperty

    @TaskAction
    fun check() {
        val output = reportFile.get().asFile.apply { parentFile.mkdirs() }
        val root = repoRoot.get().asFile
        val relativePaths = sources.files
            .map { it.relativeTo(root).invariantSeparatorsPath }
            .sorted()
        if (relativePaths.isEmpty()) {
            output.writeText("")
            return
        }
        val stdinBytes = relativePaths.joinToString("\u0000", postfix = "\u0000").toByteArray(Charsets.UTF_8)
        execOperations.javaexec {
            classpath = ktlint
            mainClass.set("com.pinterest.ktlint.Main")
            workingDir = root
            standardInput = ByteArrayInputStream(stdinBytes)
            args(
                "--relative",
                "--patterns-from-stdin=",
                "--editorconfig=${editorConfig.get().asFile.absolutePath}",
                "--reporter=plain",
                "--reporter=plain,output=${output.absolutePath}",
            )
        }
        if (!output.exists()) {
            output.writeText("")
        }
    }
}

/** Formats Kotlin sources and build scripts in place via `ktlint-cli`. */
abstract class KtlintFormatTask @Inject constructor(
    private val execOperations: ExecOperations,
) : DefaultTask() {
    @get:Classpath
    abstract val ktlint: ConfigurableFileCollection

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val editorConfig: RegularFileProperty

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    @get:Internal
    abstract val repoRoot: DirectoryProperty

    @TaskAction
    fun format() {
        val root = repoRoot.get().asFile
        val relativePaths = sources.files
            .map { it.relativeTo(root).invariantSeparatorsPath }
            .sorted()
        if (relativePaths.isEmpty()) return
        val stdinBytes = relativePaths.joinToString("\u0000", postfix = "\u0000").toByteArray(Charsets.UTF_8)
        execOperations.javaexec {
            classpath = ktlint
            mainClass.set("com.pinterest.ktlint.Main")
            workingDir = root
            standardInput = ByteArrayInputStream(stdinBytes)
            args(
                "--format",
                "--relative",
                "--patterns-from-stdin=",
                "--editorconfig=${editorConfig.get().asFile.absolutePath}",
                "--reporter=plain",
            )
        }
    }
}
