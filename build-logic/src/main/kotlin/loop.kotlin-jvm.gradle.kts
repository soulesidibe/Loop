import loop.buildlogic.TestRunFolderService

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

// Shared by all modules. The records are in the root build folder, so a run finds what a killed one left.
val testRunFolder =
    gradle.sharedServices.registerIfAbsent("testRunFolder", TestRunFolderService::class) {
        parameters.records.set(rootDir.resolve("build/test-runs"))
    }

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
    // The temporary folder of the test JVMs and of what they start is the one folder of this run, deleted when the build
    // ends. Read when the task runs, never an input of it, so the build cache key does not depend on it, and a reused
    // configuration cache never hands over the folder of another run.
    usesService(testRunFolder)
    val runFolder = testRunFolder
    jvmArgumentProviders.add(CommandLineArgumentProvider { listOf("-Djava.io.tmpdir=${runFolder.get().path}") })
    doFirst { (this as Test).environment("TMPDIR", runFolder.get().path.toString()) }
    testLogging {
        events("passed", "skipped", "failed")
        // Loop-348: the default short format prints only the class and the line of a failure, so a CI log never said
        // which assertion failed; the full format prints its message too.
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
