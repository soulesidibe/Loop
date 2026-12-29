package loop.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.testing.CliktCommandTestResult
import com.github.ajalt.clikt.testing.test
import com.github.ajalt.mordant.rendering.AnsiLevel
import loop.cli.starter.StarterCheck
import loop.core.secrets.KeychainSecrets
import loop.core.template.TemplateEngine
import loop.core.verify.ProtectedPaths
import loop.core.workflow.AutoMergeConfig
import loop.core.workflow.KindConfig
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile
import kotlin.io.path.deleteRecursively
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.readText
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds
import java.nio.file.attribute.PosixFilePermissions.fromString as permissions

/**
 * What the tests of `loop init` share: a project folder, a home folder and a run of [InitCommand] on them. The `PATH` is a
 * fake lookup and the doctor a stand in, so no test depends on the machine that runs it.
 */
internal abstract class InitCommandFixture {
    @TempDir
    lateinit var root: Path

    /** The name of the [project] folder, set before its first use. */
    protected var folder = "widgets"
    protected val project: Path by lazy { root.resolve(folder).createDirectories() }
    protected val home: Path by lazy { root.resolve("home").createDirectories() }
    protected val loopHome: Path by lazy { root.resolve("loop-home").createDirectories() }
    protected val keychainFile: Path by lazy { home.resolve("Library/Keychains/${KeychainSecrets.DEFAULT_FILE_NAME}") }

    protected val token = "github_pat_r108InitToken0123456789abcdefghijkl"

    protected val repo by lazy { TestRepo(project, home) }

    protected val gitEnv: Map<String, String> by lazy { repo.env + ("PATH" to (System.getenv("PATH") ?: "/usr/bin:/bin")) }

    protected fun gitRepository(remote: String? = null) {
        repo.init(seed = false)
        if (remote != null) repo.git("remote", "add", "origin", remote)
    }

    /** The fake `security`: unlocks any file and answers every item with [token], or with no item when [itemExists] is false. */
    protected fun security(itemExists: Boolean = true): Path =
        root.resolve("fake-security-$itemExists").also { script ->
            script.writeText(
                """
                |#!/bin/sh
                |if [ "${'$'}1" = unlock-keychain ]; then exit 0; fi
                |if [ "$itemExists" = true ]; then printf '%s\n' "$token"; exit 0; fi
                |echo "security: The specified item could not be found in the keychain." >&2
                |exit 44
                |
                """.trimMargin(),
            )
            script.setPosixFilePermissions(permissions("rwx------"))
        }

    protected fun keychainFileExists() {
        keychainFile.parent.createDirectories()
        if (!Files.exists(keychainFile)) keychainFile.createFile()
    }

    protected fun host(
        osName: String,
        env: Map<String, String> = emptyMap(),
        security: Path = security(),
    ): Host {
        val processEnv = gitEnv + mapOf("LOOP_HOME" to loopHome.toString()) + env
        return Host(
            env = processEnv,
            launcherProperty = null,
            userHome = home.toString(),
            loopVersion = "0.5.0",
            workingDir = project,
            keychain = KeychainSecrets(security = security, env = processEnv, file = keychainFile),
            osName = osName,
        )
    }

    /** What the doctor stand in got, the path of the workflow, once per run. */
    protected val doctorRuns = mutableListOf<String>()

    protected inner class FakeDoctor(
        override val runnerSignedIn: Boolean = false,
    ) : CliktCommand(name = "doctor"),
        RunnerSignInReport {
        private val path by argument()

        override fun run() {
            doctorRuns += path
            echo("doctor checked $path")
        }
    }

    /** How often init dropped what a person typed before a question. */
    protected var typedAheadDrops = 0

    protected fun init(
        vararg args: String,
        osName: String = MAC,
        tools: Set<String> = setOf("claude"),
        env: Map<String, String> = emptyMap(),
        stdin: String = "",
        security: Path = security(),
        doctor: ((Host) -> CliktCommand)? = null,
        gitTimeout: kotlin.time.Duration = 10.seconds,
        toolPaths: Map<String, Path> = emptyMap(),
        /** Whether a person types the answers at a terminal, where init asks more about a tool it does not know. */
        terminal: Boolean = false,
        /** Whether the output is a terminal too, where a person reads the text before an answer. */
        outputTerminal: Boolean = terminal,
        /** Installed iOS simulator runtimes for [XcodeProject] (such as `listOf("18.4")`), null to skip runtime version checks in tests. */
        iosRuntimes: () -> List<String>? = { null },
        /** What the setup of a GitHub App reaches: by default, a GitHub that does not answer and no browser. */
        gitHubApp: GitHubAppTools = NO_GITHUB,
        /** The colors of the terminal. */
        colors: AnsiLevel = AnsiLevel.NONE,
    ): CliktCommandTestResult {
        val host = host(osName, env, security)
        val command =
            InitCommand(
                host,
                tool = { name -> toolPaths[name] ?: if (name in tools) Path.of("/usr/local/bin/$name") else null },
                doctor = doctor?.let { { it(host) } } ?: { FakeDoctor() },
                gitTimeout = gitTimeout,
                dropTypedAhead = { typedAheadDrops++ },
                iosRuntimes = iosRuntimes,
                gitHubApp = gitHubApp,
            )
        return command.test(
            args.toList(),
            stdin = stdin,
            ansiLevel = colors,
            inputInteractive = terminal,
            outputInteractive = outputTerminal,
        )
    }

    /** The output at a terminal with the lines that Loop broke at the width joined again, so a test finds a whole sentence. */
    protected fun CliktCommandTestResult.joined(): CliktCommandTestResult {
        val join = { text: String -> text.replace(Regex("(?<=\\S)\n {2,}(?=\\S)"), " ") }
        return copy(stdout = join(stdout), output = join(output))
    }

    protected val workflow: Path get() = project.resolve("WORKFLOW.md")

    protected fun written(): String = workflow.readText()

    /**
     * The workflow, loaded with the startup checks `loop run` makes, the same [StartupChecks], with no key that Loop does
     * not read; fails the test with the reason.
     */
    protected fun assertLoads(
        osName: String,
        env: Map<String, String> = emptyMap(),
    ) {
        val host = host(osName, env)
        val loaded = StartupChecks(host, TemplateEngine()).load(host.workflowLoader(), workflow)
        loaded.exceptionOrNull()?.let { fail("${(it as? StartupFailure)?.sentence ?: it}\n${written()}") }
        val unread = loaded.getOrThrow().configWarnings.filter { "Loop ignores it" in it }
        assertEquals(emptyList(), unread, written())
    }

    /** The `code` kind of the written workflow, once it passed the startup checks on macOS. */
    protected fun code(): KindConfig {
        assertLoads(MAC)
        val config =
            host(MAC)
                .workflowLoader()
                .load(workflow)
                .getOrThrow()
                .config
        return assertNotNull(config.kinds).code
    }

    /** A `package.json` whose `test` script is [test], none when null, with [more] keys after it. */
    protected fun packageJson(
        test: String? = "node --test",
        more: String = "",
    ) {
        val scripts = if (test == null) "{}" else """{"test": "${test.replace("\"", "\\\"")}"}"""
        project.resolve("package.json").writeText("""{"name": "widgets", "scripts": $scripts$more}""" + "\n")
    }

    /** The workflow written with [stdin] as the answers, runner then check, on a project with [buildFile] and no remote. */
    protected fun answered(
        buildFile: String,
        stdin: String,
    ): String {
        if (buildFile == "package.json") packageJson() else project.resolve(buildFile).writeText("{}\n")
        if (!project.resolve(".git").isDirectory()) gitRepository()
        val result = init("--force", stdin = stdin)
        assertEquals(0, result.statusCode, result.output)
        return written()
    }

    /** Loop-552: the `sandbox:` block of the written workflow, up to the `agent:` key. */
    protected fun sandboxBlock(text: String = written()): String = text.substringAfter("\nsandbox:\n").substringBefore("\nagent:\n")

    /** The hosts the [sandbox] block opens, in its order. */
    protected fun hosts(sandbox: String = sandboxBlock()): List<String> =
        Regex("""(?m)^      - "?([^"\n]+)"?$""").findAll(sandbox.substringAfter("    allow:\n", "")).map { it.groupValues[1] }.toList()

    /** Writes [files], by their path in the project. */
    protected fun files(vararg files: Pair<String, String>) =
        files.forEach { (name, text) -> project.resolve(name).also { it.parent.createDirectories() }.writeText(text) }

    /** The check command of a new project that holds [written] alone, or null for the placeholder. */
    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    protected fun check(
        vararg written: Pair<String, String>,
        osName: String = MAC,
        toolPaths: Map<String, Path> = emptyMap(),
    ): String? {
        if (project.exists()) project.deleteRecursively()
        project.createDirectories()
        gitRepository()
        files(*written)
        val result = init("--force", "--yes", osName = osName, toolPaths = toolPaths)
        assertEquals(0, result.statusCode, result.output)
        assertLoads(osName)
        return checkCommand()
    }

    /** The check that init offers, before any answer, for a new project that holds [written] alone. */
    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    protected fun starterCheck(vararg written: Pair<String, String>): StarterCheck {
        if (project.exists()) project.deleteRecursively()
        project.createDirectories()
        files(*written)
        return StarterFound.read(project, host(MAC), { null }).check
    }

    /**
     * With the protected paths of [check], a change to each of the [held] files makes an auto merge wait, and a change to
     * one of the [free] files does not, as the matcher of the engine reads them. Each path holds one of [held], so that
     * none is dead, and each of [held] needs one, since Loop's own list does not have it.
     */
    protected fun assertProtects(
        check: StarterCheck,
        held: List<String>,
        free: List<String>,
    ) {
        val own = AutoMergeConfig.DEFAULT_PROTECTED_PATHS
        // As AutoMerge reads them.
        val extra = ProtectedPaths(check.protectedPaths, ignoreCase = true)
        held.forEach { assertNotNull(extra.match(it), "$it is not protected") }
        held.forEach { assertNull(ProtectedPaths(own, ignoreCase = true).match(it), "Loop's own list has $it") }
        val all = ProtectedPaths(own + check.protectedPaths, ignoreCase = true)
        free.forEach { assertNull(all.match(it), "$it is protected") }
        check.protectedPaths.forEach { path ->
            assertTrue(held.any { ProtectedPaths(listOf(path), ignoreCase = true).match(it) != null }, "$path holds none of the files")
        }
        assertEquals(check.protectedPaths.distinctBy { it.lowercase() }, check.protectedPaths)
    }

    /** The files that hold an auto merge in a project of any type. */
    protected val heldInAnyProject =
        listOf(
            "Makefile",
            "tools/makefile",
            "GNUmakefile",
            "rules/common.mk",
            "justfile",
            "tools/Justfile",
            ".justfile",
            "Taskfile.yml",
            "taskfile.yaml",
            "Taskfile.dist.yml",
            "Dockerfile",
            "server/Dockerfile",
            ".tool-versions",
            "mise.toml",
            ".mise.toml",
        )

    /** The check command of the written workflow, with no YAML escapes, or null for the placeholder. */
    protected fun checkCommand(): String? =
        Regex("""run: "(.+)" }""")
            .find(written())
            ?.groupValues
            ?.get(1)
            ?.replace("\\\"", "\"")
            ?.takeIf { PLACEHOLDER !in written() }

    protected companion object {
        val NO_GITHUB =
            GitHubAppTools({ _, _, _, _ -> throw IOException("no network") }, { false }, returnPressed = { true }, login = { null })
        const val MAC = "Mac OS X"
        const val LINUX = "Linux"
        const val SET_CHECK = "Set the check command in WORKFLOW.md before the first run"
        const val PLACEHOLDER = """- { type: command, run: "echo 'set the check command' >&2; exit 1" }"""
    }
}
