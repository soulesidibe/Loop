import java.io.File

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("org.jlleitschuh.gradle.ktlint")
}

group = "loop"

val libs = versionCatalogs.named("libs")

kotlin {
    jvmToolchain(21)
    compilerOptions {
        // Warnings fail the build. Escape hatch: suppress one warning at its
        // site with @Suppress and a reason, or, for a module-wide blocker, set
        // allWarningsAsErrors = false in that module's build file with a comment
        // linking the issue that removes it.
        allWarningsAsErrors.set(true)
    }
}

dependencies {
    "testImplementation"(kotlin("test"))
    "testImplementation"(platform(libs.findLibrary("junit-bom").get()))
    "testImplementation"(libs.findLibrary("junit-jupiter").get())
    "testRuntimeOnly"(libs.findLibrary("junit-platform-launcher").get())
}

// m5-03: `-PseatbeltTests` keeps only the real Seatbelt tests, for the macOS CI job. A test class whose name ends in
// `SeatbeltTest` (singular, `SeatbeltTests` does not match) runs there, in any module, with no workflow edit. A module
// with no such class passes. Each module keeps its own Test setup, such as cli's installed launcher.
val seatbeltTestsOnly = providers.gradleProperty("seatbeltTests").isPresent

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    if (seatbeltTestsOnly) {
        filter.includeTestsMatching("*SeatbeltTest")
        filter.isFailOnNoMatchingTests = false
    }
    // Run test classes across worker JVMs so each fork keeps its own ForkJoinPool.commonPool() and modules do not oversubscribe.
    maxParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)
    // Keep sqlite-jdbc's native library extraction out of the host's TMPDIR, which can hold hundreds of thousands of files.
    val sqliteTmpDir = layout.buildDirectory.dir("tmp/sqlite")
    jvmArgumentProviders.add(
        CommandLineArgumentProvider {
            val dir = sqliteTmpDir.get().asFile
            dir.mkdirs()
            listOf("-Dorg.sqlite.tmpdir=${dir.absolutePath}")
        },
    )
    // m5-40: the test JVM's temporary folder is TMPDIR when it names a folder, nothing is added otherwise. The JVM ignores
    // TMPDIR on macOS and uses the user temporary folder, where Loop's sandbox denies every entry named loop*. Under Loop's
    // sandbox TMPDIR is the check's (or the attempt's) own folder; elsewhere it is the user temporary folder already, or
    // unset on Linux CI. Read when the task runs, never an input of it, so the build cache key does not depend on it.
    jvmArgumentProviders.add(
        CommandLineArgumentProvider {
            System
                .getenv("TMPDIR")
                ?.takeIf { it.isNotBlank() && File(it).isDirectory }
                ?.let { listOf("-Djava.io.tmpdir=$it") }
                .orEmpty()
        },
    )
    // Refresh TMPDIR in the forked test JVM's environment at execution time so reusing Gradle's configuration cache
    // across agent and check runs never hands a deleted TMPDIR to test subprocesses such as `loop run`.
    doFirst {
        val testTask = this as Test
        val rawTmp = System.getenv("TMPDIR")
        if (rawTmp != null) {
            if (rawTmp.isNotBlank() && File(rawTmp).isDirectory) {
                testTask.environment("TMPDIR", rawTmp)
            } else {
                testTask.logger.warn(
                    "TMPDIR is set to '{}' which is not an existing directory; keeping test task TMPDIR unchanged",
                    rawTmp,
                )
            }
        }
    }
    testLogging {
        events("passed", "skipped", "failed")
        // Loop-348: the default short format prints only the class and the line of a failure, so a CI log never said
        // which assertion failed; the full format prints its message too.
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
