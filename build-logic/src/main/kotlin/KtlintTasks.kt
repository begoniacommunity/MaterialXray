import com.pinterest.ktlint.rule.engine.api.Code
import com.pinterest.ktlint.rule.engine.api.KtLintParseException
import com.pinterest.ktlint.rule.engine.api.KtLintRuleEngine
import com.pinterest.ktlint.rule.engine.core.api.AutocorrectDecision
import com.pinterest.ktlint.ruleset.standard.StandardRuleSetProvider
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileType
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Classpath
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

private const val MAX_KTLINT_THREADS = 4

internal interface KtlintWorkParameters : WorkParameters {
    val files: ListProperty<File>
    val repoRoot: DirectoryProperty
    val reportFile: RegularFileProperty
    val format: Property<Boolean>
}

internal abstract class KtlintWorkAction : WorkAction<KtlintWorkParameters> {
    override fun execute() {
        val root = parameters.repoRoot.get().asFile
        val files = parameters.files.get()
        val formatMode = parameters.format.get()
        val output = parameters.reportFile.orNull?.asFile?.apply { parentFile.mkdirs() }

        if (files.isEmpty()) {
            output?.writeText("")
            return
        }

        val engine = KtLintRuleEngine(
            ruleProviders = StandardRuleSetProvider().getRuleProviders(),
            isInvokedFromCli = true,
        )
        val violationsByFile = ConcurrentHashMap<String, List<String>>()
        fun processFile(file: File) {
            val relativePath = file.relativeTo(root).invariantSeparatorsPath
            val code = Code.fromFile(file)
            val errors = mutableListOf<String>()
            try {
                if (formatMode) {
                    val formatted = engine.format(code) { error ->
                        if (!error.canBeAutoCorrected) {
                            errors += "$relativePath:${error.line}:${error.col}: ${error.detail} (${error.ruleId.value})"
                        }
                        AutocorrectDecision.ALLOW_AUTOCORRECT
                    }
                    if (formatted != code.content) {
                        file.writeText(formatted, Charsets.UTF_8)
                    }
                } else {
                    engine.lint(code) { error ->
                        errors += "$relativePath:${error.line}:${error.col}: ${error.detail} (${error.ruleId.value})"
                    }
                }
            } catch (error: KtLintParseException) {
                val detail = error.message?.removePrefix("${error.line}:${error.col} ") ?: "Not a valid Kotlin file"
                errors += "$relativePath:${error.line}:${error.col}: $detail (parse-error)"
            }
            if (errors.isNotEmpty()) {
                violationsByFile[relativePath] = errors
            }
        }
        try {
            val parallelism = minOf(files.size, Runtime.getRuntime().availableProcessors(), MAX_KTLINT_THREADS)
            if (parallelism <= 1) {
                files.forEach(::processFile)
            } else {
                val executor = Executors.newFixedThreadPool(parallelism)
                try {
                    val futures: List<Future<*>> = files.map { file -> executor.submit { processFile(file) } }
                    futures.forEach { it.get() }
                } finally {
                    executor.shutdownNow()
                }
            }
        } finally {
            engine.trimMemory()
        }

        val allViolations = violationsByFile.entries
            .sortedBy { it.key }
            .flatMap { it.value }
        val reportText = if (allViolations.isEmpty()) "" else allViolations.joinToString("\n", postfix = "\n")
        output?.writeText(reportText)

        if (allViolations.isNotEmpty()) {
            System.err.print(reportText)
            throw GradleException(
                "ktlint found ${allViolations.size} violation(s) across ${violationsByFile.size} file(s).",
            )
        }
    }
}

/**
 * Checks Kotlin sources and build scripts inside an isolated Gradle worker using `KtLintRuleEngine`.
 *
 * Uses [InputChanges] so incremental edits only re-check modified or added files while edits to
 * `.editorconfig` or the ktlint classpath still trigger a full repository scan.
 */
@CacheableTask
abstract class KtlintCheckTask @Inject constructor(
    private val workerExecutor: WorkerExecutor,
) : DefaultTask() {
    @get:Classpath
    abstract val ktlint: ConfigurableFileCollection

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val editorConfig: RegularFileProperty

    @get:Incremental
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    @get:Internal
    abstract val repoRoot: DirectoryProperty

    @get:OutputFile
    abstract val reportFile: RegularFileProperty

    @TaskAction
    fun check(inputChanges: InputChanges) {
        val root = repoRoot.get().asFile
        val filesToCheck = if (inputChanges.isIncremental) {
            inputChanges.getFileChanges(sources)
                .filter { it.fileType == FileType.FILE && it.changeType != ChangeType.REMOVED }
                .map { it.file }
        } else {
            sources.files.filter(File::isFile)
        }.sortedBy { it.relativeTo(root).invariantSeparatorsPath }

        if (filesToCheck.isEmpty()) {
            reportFile.get().asFile.apply {
                parentFile.mkdirs()
                writeText("")
            }
            return
        }

        workerExecutor.processIsolation {
            classpath.from(ktlint)
            forkOptions {
                maxHeapSize = "1g"
            }
        }.submit(KtlintWorkAction::class.java) {
            files.set(filesToCheck)
            repoRoot.set(this@KtlintCheckTask.repoRoot)
            reportFile.set(this@KtlintCheckTask.reportFile)
            format.set(false)
        }
    }
}

/** Formats Kotlin sources and build scripts in place via `KtLintRuleEngine` in an isolated worker. */
abstract class KtlintFormatTask @Inject constructor(
    private val workerExecutor: WorkerExecutor,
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
        val filesToFormat = sources.files
            .filter(File::isFile)
            .sortedBy { it.relativeTo(root).invariantSeparatorsPath }
        if (filesToFormat.isEmpty()) return

        workerExecutor.processIsolation {
            classpath.from(ktlint)
            forkOptions {
                maxHeapSize = "1g"
            }
        }.submit(KtlintWorkAction::class.java) {
            files.set(filesToFormat)
            repoRoot.set(this@KtlintFormatTask.repoRoot)
            format.set(true)
        }
    }
}
