import java.io.File
import org.gradle.api.attributes.Bundling
import org.gradle.api.attributes.Category
import org.gradle.api.attributes.LibraryElements
import org.gradle.api.attributes.Usage
import org.gradle.api.attributes.java.TargetJvmEnvironment

plugins {
    base
    // Puts build-logic, and with it AGP, Kotlin and the other plugins it applies, on the root
    // classpath, so every project shares one copy instead of loading its own.
    id("materialxray.android.application") apply false
    alias(libs.plugins.protobuf) apply false
    alias(libs.plugins.sentry.android) apply false
}

fun ConfigurationContainer.createCliClasspath(name: String) = create(name) {
    isCanBeConsumed = false
    isCanBeResolved = true
    attributes {
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
        attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.EXTERNAL))
        attribute(TargetJvmEnvironment.TARGET_JVM_ENVIRONMENT_ATTRIBUTE, objects.named(TargetJvmEnvironment.STANDARD_JVM))
    }
}

// Single-JVM ktlint and syntax-only detekt across the whole repository: avoids spawning dozens of
// process-isolated workers and never couples checks to KSP, protobuf, or Kotlin compilation.
val ktlintClasspath = configurations.createCliClasspath("ktlintClasspath")
val detektClasspath = configurations.createCliClasspath("detektClasspath")

dependencies {
    ktlintClasspath(libs.ktlint.cli)
    detektClasspath(libs.detekt.cli)
    detektClasspath(libs.detekt.compose)
}

val ktlintSources = files(
    layout.projectDirectory.asFileTree.matching { include("*.kts") },
    layout.projectDirectory.dir("build-logic").asFileTree.matching {
        include("*.kts", "src/**/*.kt", "src/**/*.kts")
    },
    subprojects.map { subproject ->
        subproject.layout.projectDirectory.asFileTree.matching {
            include("*.kts", "src/**/*.kt", "src/**/*.kts")
        }
    },
)

val ktlintCheck = tasks.register<KtlintCheckTask>("ktlintCheck") {
    group = "verification"
    description = "Checks Kotlin source and build script formatting with ktlint."
    ktlint.from(ktlintClasspath)
    editorConfig.set(layout.projectDirectory.file(".editorconfig"))
    sources.from(ktlintSources)
    repoRoot.set(layout.projectDirectory)
    reportFile.set(layout.buildDirectory.file("reports/ktlint/ktlint.txt"))
}

tasks.register<KtlintFormatTask>("ktlintFormat") {
    group = "formatting"
    description = "Formats Kotlin sources and build scripts with ktlint."
    ktlint.from(ktlintClasspath)
    editorConfig.set(layout.projectDirectory.file(".editorconfig"))
    sources.from(ktlintSources)
    repoRoot.set(layout.projectDirectory)
}

val detektSourceDirs = (subprojects.map { it.projectDir.resolve("src") } + projectDir.resolve("build-logic/src"))
    .filter(File::isDirectory)
    .map { it.relativeTo(projectDir).invariantSeparatorsPath }
    .sorted()

val detekt = tasks.register<DetektCheckTask>("detekt") {
    group = "verification"
    description = "Runs syntax-only detekt across all modules in a single JVM."
    detekt.from(detektClasspath)
    configFile.set(layout.projectDirectory.file("config/detekt/detekt.yml"))
    inputDirs.set(detektSourceDirs)
    detektSourceDirs.forEach { dir ->
        sources.from(layout.projectDirectory.dir(dir).asFileTree.matching { include("**/*.kt", "**/*.kts") })
    }
    repoRoot.set(layout.projectDirectory)
    reportFile.set(layout.buildDirectory.file("reports/detekt/detekt.md"))
}

tasks.named("check") {
    dependsOn(ktlintCheck, detekt)
}
