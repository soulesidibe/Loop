package loop.cli

import com.github.ajalt.clikt.testing.CliktCommandTestResult
import com.github.ajalt.clikt.testing.test
import loop.core.secrets.KeychainSecrets
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import java.nio.file.attribute.PosixFilePermissions.fromString as permissions

/**
 * r1-06: `loop doctor` reports, one line per check, what `loop run` needs on this machine, with the fix of each line that
 * is not `ok`, and changes nothing. The machine it reads, Java, the tools on the `PATH` and the free disk, is a
 * [DoctorMachine] the test gives, and `security` is a fake, so no test depends on the machine that runs it.
 */
class DoctorCommandTest {
    @TempDir
    lateinit var root: Path

    private val fixture by lazy { LoopFixture(root) }

    private val install: Path by lazy { root.resolve("install").createDirectories() }

    private val service = "loop-doctor-token"

    /** Matches no token pattern of the redactor, so only a redactor that learned it hides it. */
    private val value = "r106-doctor-value-Zq81Lm4Xc0Pv"

    /** The fake `security`: unlocks any file, answers [service] with [value] when [itemExists], else as a missing item. */
    private fun security(itemExists: Boolean): Path =
        root.resolve("fake-security-$itemExists").also { script ->
            script.writeText(
                """
                |#!/bin/sh
                |if [ "${'$'}1" = unlock-keychain ]; then exit 0; fi
                |if [ "${'$'}3" = "$service" ] && [ "$itemExists" = true ]; then printf '%s\n' "$value"; exit 0; fi
                |echo "security: The specified item could not be found in the keychain." >&2
                |exit 44
                |
                """.trimMargin(),
            )
            script.setPosixFilePermissions(permissions("rwx------"))
        }

    private val keychainFile: Path by lazy { fixture.homeDir.resolve("Library/Keychains/${KeychainSecrets.DEFAULT_FILE_NAME}") }

    /** A machine where every machine check passes: Java 25 from the install's runtime, git and caffeinate, 100 GB free. */
    private fun machine(
        javaFeature: Int = 25,
        freeBytes: Long = 100 * GB,
        tools: Set<String> = setOf("git", "caffeinate"),
    ): DoctorMachine =
        DoctorMachine(
            javaVersion = "$javaFeature.0.1",
            javaFeature = javaFeature,
            javaHome = install.resolve("runtime"),
            installHome = install,
            tool = { name -> if (name in tools) Path.of("/usr/bin/$name") else null },
            toolVersion = { path -> "${path.fileName} version 1.0" },
            freeBytes = { freeBytes },
        )

    private fun doctor(
        vararg args: String,
        machine: DoctorMachine = machine(),
        env: Map<String, String> = emptyMap(),
        security: Path = security(itemExists = true),
        osName: String = "Mac OS X",
        cwd: Path = fixture.projectDir,
    ): CliktCommandTestResult {
        val processEnv =
            mapOf(
                "HOME" to fixture.homeDir.toString(),
                "LOOP_HOME" to fixture.loopHome.toString(),
                "PATH" to (System.getenv("PATH") ?: "/usr/bin:/bin"),
                "GIT_CONFIG_NOSYSTEM" to "1",
            ) + env
        val host =
            Host(
                env = processEnv,
                launcherProperty = null,
                userHome = fixture.homeDir.toString(),
                loopVersion = "0.5.0",
                workingDir = cwd,
                keychain = KeychainSecrets(security = security, env = processEnv, file = keychainFile),
                osName = osName,
            )
        return DoctorCommand(host, { machine }).test(args.toList())
    }

    private fun CliktCommandTestResult.line(name: String): String =
        stdout.lines().firstOrNull { it.drop(STATUS_WIDTH).startsWith("$name:") } ?: kotlin.test.fail("no line $name in\n$output")

    private fun withPullRequestToken(token: String) {
        fixture.writeWorkflow(
            extra =
                """
                |kinds:
                |  code:
                |    delivery:
                |      pull_request:
                |        repo: acme/widgets
                |        token: $token
                |        allow_classic_token: true
                |    verify:
                |      checks:
                |        - { type: command, run: "true" }
                """.trimMargin(),
        )
    }

    private fun keychainFileExists() {
        keychainFile.parent.createDirectories()
        if (!Files.exists(keychainFile)) keychainFile.createFile()
    }

    @Test
    fun `every check passes on a sound machine and workflow, exit 0`() {
        val result = doctor()

        assertEquals(0, result.statusCode, result.output)
        assertContains(result.line("loop"), "0.5.0")
        assertEquals("ok    java: Java 25.0.1 at ${install.resolve("runtime")}, from runtime", result.line("java"))
        assertEquals("ok    git: git version 1.0 at /usr/bin/git", result.line("git"))
        assertContains(result.line("workflow"), "ok    workflow: ${fixture.workflow.toRealPath()} passes the startup checks of loop run")
        assertTrue(result.line("tracker default").startsWith("ok    tracker default: "), result.output)
        assertTrue(result.line("disk").startsWith("ok    disk: 100.0 GB free under "), result.output)
        assertEquals("ok    caffeinate: /usr/bin/caffeinate keeps the Mac awake during a run", result.line("caffeinate"))
        assertFalse(result.stdout.lines().any { it.startsWith("warn") || it.startsWith("fail") }, result.output)
        assertTrue(result.stdout.trimEnd().endsWith("Every check passed."), result.output)
    }

    @Test
    fun `a missing keychain item fails naming loop keychain set`() {
        keychainFileExists()
        withPullRequestToken("keychain:$service")

        val result = doctor(security = security(itemExists = false))

        assertEquals(1, result.statusCode, result.output)
        val line = result.line("keychain:$service")
        assertTrue(line.startsWith("fail"), result.output)
        assertContains(line, "is not in Loop's keychain file $keychainFile")
        assertContains(line, "Fix: run loop keychain set $service.")
    }

    @Test
    fun `a missing keychain file fails naming loop keychain init`() {
        withPullRequestToken("keychain:$service")

        val result = doctor()

        assertEquals(1, result.statusCode, result.output)
        val line = result.line("keychain:$service")
        assertTrue(line.startsWith("fail"), result.output)
        assertContains(line, "does not exist")
        assertContains(line, "Fix: run loop keychain init, then loop keychain set $service.")
    }

    @Test
    fun `a keychain reference off macOS fails`() {
        keychainFileExists()
        withPullRequestToken("keychain:$service")

        val result = doctor(osName = "Linux")

        assertEquals(1, result.statusCode, result.output)
        val line = result.line("keychain:$service")
        assertTrue(line.startsWith("fail"), result.output)
        assertContains(line, "only macOS")
        assertFalse(result.stdout.contains("caffeinate"), result.output)
    }

    @Test
    fun `an unset NAME fails naming the variable`() {
        withPullRequestToken("\$LOOP_DOCTOR_TOKEN")

        val result = doctor()

        assertEquals(1, result.statusCode, result.output)
        assertEquals(
            "fail  \$LOOP_DOCTOR_TOKEN: is not set. Fix: export LOOP_DOCTOR_TOKEN in the shell that starts loop run.",
            result.line("\$LOOP_DOCTOR_TOKEN"),
        )
        // The startup checks fail on the same variable, and the fix points at the secret line.
        assertContains(result.line("workflow"), "Fix: fix the secret lines above first.")
    }

    @Test
    fun `a blank NAME fails naming the variable`() {
        withPullRequestToken("\$LOOP_DOCTOR_TOKEN")

        val result = doctor(env = mapOf("LOOP_DOCTOR_TOKEN" to "  "))

        assertEquals(1, result.statusCode, result.output)
        assertEquals(
            "fail  \$LOOP_DOCTOR_TOKEN: is blank. Fix: export LOOP_DOCTOR_TOKEN in the shell that starts loop run.",
            result.line("\$LOOP_DOCTOR_TOKEN"),
        )
    }

    @Test
    fun `no check prints a secret value, from the Keychain or from a NAME`() {
        keychainFileExists()
        withPullRequestToken("keychain:$service")
        val fromKeychain = doctor()

        withPullRequestToken("\$LOOP_DOCTOR_TOKEN")
        val fromEnv = doctor(env = mapOf("LOOP_DOCTOR_TOKEN" to value))

        assertTrue(fromKeychain.line("keychain:$service").startsWith("ok    keychain:$service: is in "), fromKeychain.output)
        assertEquals("ok    \$LOOP_DOCTOR_TOKEN: is set", fromEnv.line("\$LOOP_DOCTOR_TOKEN"))
        for (result in listOf(fromKeychain, fromEnv)) assertFalse(result.output.contains(value), result.output)
    }

    @Test
    fun `a workflow that fails the startup checks fails with their message`() {
        // m5-20: the startup preflight refuses a workflow with no sandbox block.
        fixture.writeWorkflow(sandbox = null)

        val result = doctor(fixture.workflow.toString())

        assertEquals(1, result.statusCode, result.output)
        val line = result.line("workflow")
        assertTrue(line.startsWith("fail  workflow: "), result.output)
        assertContains(line, "sandbox")
        assertContains(line, "Fix: edit ${fixture.workflow.toRealPath()} as the message says.")
        assertFalse(result.stdout.contains("tracker default:"), result.output)
    }

    @Test
    fun `a Java under 21 fails`() {
        val result = doctor(machine = machine(javaFeature = 17))

        assertEquals(1, result.statusCode, result.output)
        val line = result.line("java")
        assertTrue(line.startsWith("fail  java: Java 17.0.1 at "), result.output)
        assertContains(line, "under 21, the minimum")
    }

    @Test
    fun `low disk warns under 5 GB with exit 0, and fails under 1 GB with exit 1`() {
        val low = doctor(machine = machine(freeBytes = 3 * GB))
        val full = doctor(machine = machine(freeBytes = GB / 2))

        assertEquals(0, low.statusCode, low.output)
        assertTrue(low.line("disk").startsWith("warn  disk: 3.0 GB free under "), low.output)
        assertContains(low.line("disk"), "Fix: free disk space under ")
        assertTrue(low.stdout.trimEnd().endsWith("No check failed, 1 warning."), low.output)
        assertEquals(1, full.statusCode, full.output)
        assertTrue(full.line("disk").startsWith("fail  disk: 0.5 GB free under "), full.output)
    }

    @Test
    fun `missing git fails and missing caffeinate warns`() {
        val result = doctor(machine = machine(tools = emptySet()))

        assertEquals(1, result.statusCode, result.output)
        assertTrue(result.line("git").startsWith("fail  git: not found on the PATH. Fix: "), result.output)
        assertTrue(result.line("caffeinate").startsWith("warn  caffeinate: not found on the PATH. Fix: "), result.output)
    }

    @Test
    fun `with no workflow only the machine wide checks run, and it says so`() {
        val empty = root.resolve("empty").createDirectories()

        val result = doctor(cwd = empty)

        assertEquals(0, result.statusCode, result.output)
        assertContains(result.stdout, "No WORKFLOW.md in $empty, so only the machine wide checks run.")
        assertFalse(result.stdout.contains("workflow:"), result.output)
        assertFalse(result.stdout.contains("tracker"), result.output)
        assertTrue(result.line("disk").startsWith("ok    disk: 100.0 GB free under ${fixture.loopHome}"), result.output)
        assertTrue(result.line("git").startsWith("ok"), result.output)
    }

    @Test
    fun `the source of Java is the install's runtime, then JAVA_HOME, then the PATH`() {
        val runtime = install.resolve("runtime").createDirectories()
        val other = root.resolve("jdk").createDirectories()

        assertEquals("runtime", javaSource(runtime, install, other.toString()))
        assertEquals("JAVA_HOME", javaSource(other, install, other.toString()))
        assertEquals("PATH", javaSource(other, install, null))
        assertEquals("PATH", javaSource(other, null, runtime.toString()))
    }

    private companion object {
        const val GB: Long = 1024L * 1024 * 1024

        /** `fail  `, the status column and its padding. */
        const val STATUS_WIDTH = 6
    }
}
