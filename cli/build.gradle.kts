import loop.buildlogic.version.GitVersion
import org.gradle.process.ExecOperations
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import javax.inject.Inject

plugins {
    id("loop.application")
}

application {
    applicationName = "loop"
    mainClass.set("loop.cli.MainKt")
    // The start script replaces the token with its own install folder (plan D7), so the
    // orchestrator knows the launcher to put on the agent's PATH.
    // sqlite-jdbc loads its native library; without this flag JDK 24 and later print a
    // restricted method warning on stderr, which breaks the key=value log (plan U3).
    applicationDefaultJvmArgs =
        listOf(
            "-Dloop.launcher=__APP_HOME__/bin/loop",
            // The build's version, written next to bin/ and lib/ by generateBuildInfo (m1-12).
            "-Dloop.buildInfo=__APP_HOME__/build-info.properties",
            "--enable-native-access=ALL-UNNAMED",
        )
}

/**
 * The build's version and full commit from git (bl-159), parsed by [GitVersion]: `0.1.0` on a tag, `0.1.0-5-g<hex>`
 * after it, the 12 hex commit with no tag reachable, each with `-dirty` for tracked changes, or `unknown` on a source
 * tree with no `.git` entry. When `.git` is present, a git failure fails loudly with stderr instead of silently
 * falling back to `unknown`. [GenerateBuildInfo] reads it at execution time; the distribution archives name themselves
 * after the version, so a build that includes them also runs git while configuring, and a new commit or a dirty tree
 * reconfigures it. Nothing compiled or tested depends on the version.
 */
abstract class GitVersionSource : ValueSource<GitVersion.Result, GitVersionSource.Parameters> {
    interface Parameters : ValueSourceParameters {
        val repository: DirectoryProperty
    }

    @get:Inject
    abstract val exec: ExecOperations

    override fun obtain(): GitVersion.Result {
        val repo = parameters.repository.get().asFile
        if (!File(repo, ".git").exists()) {
            return GitVersion.parse(null, null)
        }
        return GitVersion.parse(
            describe = git(repo, "describe", "--tags", "--match", "[0-9]*", "--abbrev=12", "--always", "--dirty"),
            fullSha = git(repo, "rev-parse", "HEAD"),
        )
    }

    /** The trimmed output of a git command in [repo]; throws [GradleException] with stderr on non-zero exit. */
    private fun git(
        repo: File,
        vararg args: String,
    ): String {
        val canonicalRepo = repo.canonicalPath
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val result =
            exec.exec {
                workingDir = repo
                // Isolate git from the owner's global and system config, which Loop's check sandbox denies, while
                // explicitly trusting this repository path in case the checkout is owned by another user.
                environment("GIT_CONFIG_GLOBAL", "/dev/null")
                environment("GIT_CONFIG_SYSTEM", "/dev/null")
                environment("GIT_CONFIG_NOSYSTEM", "1")
                commandLine(
                    listOf(
                        "git",
                        "-c",
                        "safe.directory=$canonicalRepo",
                        "-c",
                        "core.excludesFile=/dev/null",
                        "-c",
                        "core.attributesFile=/dev/null",
                    ) + args,
                )
                standardOutput = out
                errorOutput = err
                isIgnoreExitValue = true
            }
        if (result.exitValue != 0) {
            val detail = err.toString(Charsets.UTF_8).trim().ifEmpty { out.toString(Charsets.UTF_8).trim() }
            throw GradleException("git ${args.joinToString(" ")} in $canonicalRepo failed (exit ${result.exitValue}): $detail")
        }
        return out.toString(Charsets.UTF_8).trim()
    }
}

/**
 * Writes `build-info.properties` (`version=...`, `commit=<full sha>`), shipped at the root of the distribution
 * (m1-12, bl-159).
 */
abstract class GenerateBuildInfo : DefaultTask() {
    @get:Input
    abstract val version: Property<String>

    @get:Input
    abstract val commit: Property<String>

    @get:OutputFile
    abstract val output: RegularFileProperty

    @TaskAction
    fun write() {
        output.get().asFile.writeText("version=${version.get()}\ncommit=${commit.get()}\n")
    }
}

val gitVersion =
    providers.of(GitVersionSource::class) {
        parameters.repository.set(layout.projectDirectory.dir(".."))
    }

val generateBuildInfo =
    tasks.register<GenerateBuildInfo>("generateBuildInfo") {
        version.set(gitVersion.map { it.version })
        commit.set(gitVersion.map { it.commit })
        output.set(layout.buildDirectory.file("build-info/build-info.properties"))
    }

// At the app home root, never in the jar: a new commit must not change the cli classpath.
distributions {
    main {
        contents {
            from(generateBuildInfo)
        }
    }
}

dependencies {
    implementation(project(":spec-core"))
    implementation(project(":plugin-api"))
    implementation(project(":store"))
    implementation(project(":mcp"))
    implementation(project(":plugins:tracker-files"))
    implementation(project(":plugins:tracker-github"))
    implementation(project(":plugins:runner-command"))
    implementation(project(":plugins:runner-process"))
    implementation(project(":plugins:runner-claude-code"))
    // m3-02: on the classpath for plugin loading (m3-04), so the codex-app-server runner registers through its own
    // META-INF/services/loop.api.RunnerProvider (m3-17) with no change to Host.kt.
    implementation(project(":plugins:runner-codex-app-server"))
    implementation(project(":plugins:runner-acp"))
    // m4-01: on the runtime classpath for plugin loading, so each resource provider (m4-24) and exporter (m4-42)
    // registers through its own META-INF/services file, added by its own issue, with no Gradle change.
    implementation(project(":plugins:resource-ios"))
    runtimeOnly(project(":plugins:resource-android"))
    runtimeOnly(project(":plugins:export-otel"))
    // m5-03: on the runtime classpath for plugin loading, so the Seatbelt sandbox provider (m5-38) registers through its
    // own META-INF/services file, with no Gradle change.
    runtimeOnly(project(":plugins:sandbox-seatbelt"))
    implementation(libs.clikt)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    // Shared isolated test fixtures (such as IsolatedGit).
    testImplementation(testFixtures(project(":plugin-api")))
    // m2-25: the git smart HTTP server the pull request delivery test pushes to.
    testImplementation(testFixtures(project(":plugins:tracker-github")))
}

// r1-02 (#233): the launcher's check of the Java version, inserted after the Java lookup.
val launcherJavaCheck = layout.projectDirectory.file("src/launcher/java-check.sh")

tasks.startScripts {
    inputs
        .file(launcherJavaCheck)
        .withPropertyName("launcherJavaCheck")
        .withPathSensitivity(PathSensitivity.NONE)
    val javaCheckFile = launcherJavaCheck.asFile
    doLast {
        // Only the task's own properties and literals here, so the configuration cache
        // never captures the build script.
        val scripts = this as CreateStartScripts
        // DEFAULT_JVM_OPTS is single quoted in the unix script: close the quote, expand
        // APP_HOME (computed earlier in the script), reopen.
        val unix = scripts.unixScript
        // bl-159: the Java of `$APP_HOME/runtime/` first (Homebrew links its JDK there), then LOOP_JAVA_HOME, which
        // `loop run` gives its agents so their `loop tool` commands run on Loop's own Java, then JAVA_HOME, then java on
        // the PATH. Nothing is exported: agents inherit Loop's environment and must keep their own JAVA_HOME.
        val javaAnchor = "if [ -n \"\$JAVA_HOME\" ] ; then\n"
        val runtimeJava =
            "if [ -x \"\$APP_HOME/runtime/bin/java\" ] ; then\n" +
                "    JAVACMD=\$APP_HOME/runtime/bin/java\n" +
                "elif [ -n \"\$LOOP_JAVA_HOME\" ] && [ -x \"\$LOOP_JAVA_HOME/bin/java\" ] ; then\n" +
                "    JAVACMD=\$LOOP_JAVA_HOME/bin/java\n" +
                "elif [ -n \"\$JAVA_HOME\" ] ; then\n"
        // r1-02: the Java version check goes right after JAVACMD is chosen and checked.
        val checkAnchor = "\n# Increase the maximum file descriptors if we can.\n"
        val text = unix.readText()
        // A Gradle upgrade that changes the template must fail here, not silently drop the runtime lookup or the check.
        check(text.split(javaAnchor).size == 2) { "the start script template changed: no single JAVA_HOME check" }
        check(text.split(checkAnchor).size == 2) { "the start script template changed: no single MAX_FD comment" }
        unix.writeText(
            text
                .replace(javaAnchor, runtimeJava)
                .replace(checkAnchor, "\n" + javaCheckFile.readText() + checkAnchor)
                .replace("__APP_HOME__", "'\"\$APP_HOME\"'"),
        )
        val windows = scripts.windowsScript
        windows.writeText(windows.readText().replace("__APP_HOME__", "%APP_HOME%"))
    }
}

// The release archives (bl-159): loop-<version>.tar.gz and loop-<version>.zip, top folder loop-<version>/, no
// Windows launcher. installDist keeps loop.bat. The excludes match the source path of the start script.
tasks.distTar {
    compression = Compression.GZIP
    archiveExtension.set("tar.gz")
}
listOf(tasks.distTar, tasks.distZip).forEach { archive ->
    archive.configure {
        archiveVersion.set(gitVersion.map { it.version })
        exclude("**/loop.bat")
    }
}

// The version parsing (bl-159) and the temporary folder of a test run live in build-logic, free of the Gradle API, and
// are unit tested here.
kotlin.sourceSets.named("test") {
    kotlin.srcDir("../build-logic/src/main/kotlin/loop/buildlogic/version")
    kotlin.srcDir("../build-logic/src/main/kotlin/loop/buildlogic/testtemp")
}

val launcherInstallDir = layout.buildDirectory.dir("install/loop")
val cdsArchiveFile = layout.buildDirectory.file("tmp/cds/loop.jsa")

// Dynamic AppCDS archive shared by short-lived test launcher JVMs in LoopFixture (m4 / CI speedup).
val generateTestCdsArchive =
    tasks.register<Exec>("generateTestCdsArchive") {
        dependsOn(tasks.installDist)
        // Without build-info.properties: a new commit alone does not invalidate content-based inputs,
        // while outputs.upToDateWhen checks jar mtimes so the JVM never sees a stale CDS archive.
        inputs
            .files(fileTree(launcherInstallDir) { exclude("build-info.properties") })
            .withPropertyName("launcherInstall")
            .withPathSensitivity(PathSensitivity.RELATIVE)
        outputs.file(cdsArchiveFile)
        val launcher = launcherInstallDir.map { it.file("bin/loop").asFile.absolutePath }
        val installLibDir = launcherInstallDir.map { it.dir("lib").asFile }
        val archive = cdsArchiveFile.map { it.asFile.absolutePath }
        val javaHome =
            javaToolchains
                .launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) }
                .map { it.metadata.installationPath.asFile.absolutePath }
        outputs.upToDateWhen {
            val outFile = File(archive.get())
            val libDir = installLibDir.get()
            outFile.isFile &&
                libDir.isDirectory &&
                (libDir.listFiles()?.all { it.lastModified() <= outFile.lastModified() } ?: false)
        }
        executable = launcher.get()
        args("--help")
        doFirst {
            val exec = this as Exec
            val outFile = File(archive.get())
            outFile.parentFile.mkdirs()
            outFile.delete()
            exec.standardOutput = OutputStream.nullOutputStream()
            exec.environment("JAVA_HOME", javaHome.get())
            // Set when an agent of `loop run` builds Loop, and read before JAVA_HOME.
            exec.environment.remove("LOOP_JAVA_HOME")
            exec.environment(
                "LOOP_OPTS",
                "-XX:TieredStopAtLevel=1 -XX:+UseSerialGC -Xmx256m \"-XX:ArchiveClassesAtExit=${outFile.absolutePath}\"",
            )
        }
    }

// Loop's own worktree hook scripts, tested against temporary repositories (m1-04 plan R11).
val hookScriptsDir = layout.projectDirectory.dir("../scripts/hooks")

// The release scripts (r1-03, #237): BundleRuntimeScriptTest runs the module check of bundle-runtime.sh.
val releaseScriptsDir = layout.projectDirectory.dir("../scripts/release")

// The one line installer (r1-04, #238), run by InstallScriptTest against a fake release.
val installScript = layout.projectDirectory.file("../install.sh")

// Loop's own WORKFLOW.md, checked by OwnWorkflowTest (m1-12).
val rootWorkflow = layout.projectDirectory.file("../WORKFLOW.md")

// The GitHub API responses the github tracker tests recorded, served to `loop run` by GitHubRunCommandTest (bl-23).
val githubRecordedDir = layout.projectDirectory.dir("../plugins/tracker-github/src/test/resources/github/recorded")

// Repository files the cli tests find beside WORKFLOW.md (bl-207): the plugin profiles (PluginProfileDocsTest), the
// research example (SourcesCheckExampleTest, ResearchKindRunTest), the custom language page (CustomLanguageDocsTest),
// and the prompt copy and the root .gitignore (OwnWorkflowTest). A nested .gitignore that git check-ignore would also
// read must be added here.
val pluginDocsDir = layout.projectDirectory.dir("../docs/plugins")
val researchExampleDir = layout.projectDirectory.dir("../docs/examples/research")
val customLanguagePage = layout.projectDirectory.file("../docs/custom-language.md")
val ownTemplate = layout.projectDirectory.file("../spec-core/src/test/resources/prompt/own-template.md")
val rootGitignore = layout.projectDirectory.file("../.gitignore")

tasks.test {
    // Hook tests run real git in temporary repositories: no GIT_* variable from the host.
    // Strip at execution time so the configuration cache does not snapshot the host environment (including TMPDIR).
    doFirst {
        val testTask = this as Test
        testTask.environment.keys.removeIf { it.startsWith("GIT_") }
    }
    // The cli tests spawn the installed launcher end to end.
    dependsOn(tasks.installDist, generateTestCdsArchive)
    val cdsArchivePath = cdsArchiveFile.map { it.asFile.absolutePath }
    jvmArgumentProviders.add(
        CommandLineArgumentProvider {
            listOf("-Dloop.cdsArchive=${cdsArchivePath.get()}")
        },
    )
    // JUnit runs test classes and methods concurrently in one worker JVM, capped so spawned launcher JVMs do not oversubscribe.
    maxParallelForks = 1
    val cliParallelism = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 6)
    systemProperty("junit.jupiter.execution.parallel.enabled", "true")
    systemProperty("junit.jupiter.execution.parallel.mode.default", "concurrent")
    systemProperty("junit.jupiter.execution.parallel.mode.classes.default", "concurrent")
    systemProperty("junit.jupiter.execution.parallel.config.strategy", "fixed")
    systemProperty("junit.jupiter.execution.parallel.config.fixed.parallelism", cliParallelism.toString())
    // Without build-info.properties: a new commit alone does not rerun the cli tests.
    inputs
        .files(fileTree(launcherInstallDir) { exclude("build-info.properties") })
        .withPropertyName("launcherInstall")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs
        .dir(hookScriptsDir)
        .withPropertyName("hookScripts")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs
        .file(rootWorkflow)
        .withPropertyName("rootWorkflow")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("loop.hooksDir", hookScriptsDir.asFile.absolutePath)
    inputs
        .dir(releaseScriptsDir)
        .withPropertyName("releaseScripts")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("loop.releaseScriptsDir", releaseScriptsDir.asFile.absolutePath)
    inputs
        .file(installScript)
        .withPropertyName("installScript")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("loop.installScript", installScript.asFile.absolutePath)
    inputs
        .dir(githubRecordedDir)
        .withPropertyName("githubRecorded")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs
        .dir(pluginDocsDir)
        .withPropertyName("pluginDocs")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs
        .dir(researchExampleDir)
        .withPropertyName("researchExample")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs
        .file(customLanguagePage)
        .withPropertyName("customLanguagePage")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs
        .file(ownTemplate)
        .withPropertyName("ownTemplate")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs
        .file(rootGitignore)
        .withPropertyName("rootGitignore")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("loop.rootWorkflow", rootWorkflow.asFile.absolutePath)
    systemProperty("loop.githubRecorded", githubRecordedDir.asFile.absolutePath)
    systemProperty(
        "loop.launcher",
        launcherInstallDir
            .get()
            .file("bin/loop")
            .asFile.absolutePath,
    )
    // Optional deterministic sharding for CI (`-PcliTestShard=1/4`): partitions all compiled top-level test
    // classes at execution time so adding or renaming tests works with the configuration cache and no class
    // (regardless of filename, package, or language) can be silently omitted.
    providers.gradleProperty("cliTestShard").orNull?.let { spec ->
        val parts = spec.split("/")
        require(parts.size == 2) { "cliTestShard must be <index>/<total> (1-based), got: $spec" }
        val shardIndex = parts[0].toInt()
        val shardTotal = parts[1].toInt()
        require(shardTotal >= 1 && shardIndex in 1..shardTotal) {
            "cliTestShard out of range: $spec"
        }
        inputs.property("cliTestShard", spec)
        val seatbeltOnly = providers.gradleProperty("seatbeltTests").isPresent
        val testSrcRootPath =
            layout.projectDirectory
                .dir("src/test/kotlin")
                .asFile.absolutePath
        doFirst {
            val testTask = this as Test
            val spawnRegex = Regex("""\b(?:fixture\.loop|fixture\.start)\(""")
            val testRegex = Regex("""@Test\b""")
            val testSrcRoot = File(testSrcRootPath)
            val sourceWeights =
                if (testSrcRoot.isDirectory) {
                    testSrcRoot
                        .walkTopDown()
                        .filter { it.isFile && it.extension == "kt" }
                        .associate { file ->
                            val text = file.readText()
                            val tests = testRegex.findAll(text).count()
                            val weight =
                                when {
                                    seatbeltOnly && tests > 0 -> text.count { it == '\n' }.toLong() + 1L
                                    tests > 0 -> spawnRegex.findAll(text).count() * 10L + tests
                                    else -> 0L
                                }
                            file.relativeTo(testSrcRoot).invariantSeparatorsPath.removeSuffix(".kt") to weight
                        }
                } else {
                    emptyMap()
                }
            val topLevelClasses =
                testTask.testClassesDirs.files
                    .filter { it.isDirectory }
                    .flatMap { dir ->
                        dir
                            .walkTopDown()
                            .filter { it.isFile && it.extension == "class" && '$' !in it.name }
                            .map { it.relativeTo(dir).invariantSeparatorsPath.removeSuffix(".class") }
                            .filter { !seatbeltOnly || it.endsWith("SeatbeltTest") }
                            .toList()
                    }.distinct()
                    .map { base -> base to (sourceWeights[base] ?: 1L) }
                    .sortedWith(compareByDescending<Pair<String, Long>> { it.second }.thenBy { it.first })
            val shardWeights = LongArray(shardTotal)
            val excluded = mutableListOf<String>()
            for ((base, weight) in topLevelClasses) {
                val target = shardWeights.indices.minBy { shardWeights[it] }
                shardWeights[target] += weight
                if (target != shardIndex - 1) {
                    excluded.add("$base.class")
                    excluded.add("$base\$*.class")
                }
            }
            testTask.exclude(excluded)
        }
    }
}

/*
 * Installs the build outside the repository for self hosting (m1-12): runs the freshly installed
 * launcher's hidden `loop install`, which refuses while a run is live and replaces the previous
 * install. Dest: `-PloopInstallDir` (relative to the repository root), else `$LOOP_HOME/install`,
 * LOOP_HOME defaulting to `~/.loop`. Never part of build or check, and never up to date.
 */
tasks.register<Exec>("installLoop") {
    group = "distribution"
    description = "Installs this build outside the repository, default \$LOOP_HOME/install"
    dependsOn(tasks.installDist)
    // Plain values and providers only, so the configuration cache never captures the build script.
    val repoDir =
        layout.projectDirectory
            .dir("..")
            .asFile.canonicalPath
    // The client's env, not the daemon's: the same LOOP_HOME and HOME a `loop run` from this shell sees.
    val home = providers.environmentVariable("HOME").orElse(providers.systemProperty("user.home"))
    val loopHome = providers.environmentVariable("LOOP_HOME").orElse(home.map { "$it/.loop" })
    val dest =
        providers
            .gradleProperty("loopInstallDir")
            .map { File(it).let { file -> if (file.isAbsolute) file else File(repoDir, it) }.path }
            .orElse(loopHome.map { "$it/install" })
    executable =
        launcherInstallDir
            .get()
            .file("bin/loop")
            .asFile.absolutePath
    argumentProviders.add(CommandLineArgumentProvider { listOf("install", "--repo", repoDir, dest.get()) })
    doFirst {
        val exec = this as Exec
        exec.environment("LOOP_HOME", loopHome.get())
        exec.environment("HOME", home.get())
    }
    outputs.upToDateWhen { false }
}
