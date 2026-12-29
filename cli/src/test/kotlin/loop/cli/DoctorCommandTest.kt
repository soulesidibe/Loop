package loop.cli

import com.github.ajalt.clikt.testing.CliktCommandTestResult
import com.github.ajalt.clikt.testing.test
import com.sun.net.httpserver.HttpServer
import loop.core.secrets.KeychainSecrets
import loop.core.verify.CoreChecks
import loop.core.workflow.WorkflowFile
import loop.tracker.github.BranchRules
import org.junit.jupiter.api.io.TempDir
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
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
    private fun security(itemExists: Boolean): Path = security(item = if (itemExists) value else null)

    /**
     * A fake `security` whose `unlock-keychain` exits [unlockExit] and whose read of [service] prints [item] and exits 0,
     * exits [readExit] when it is not 0, or answers as a missing item when [item] is null.
     */
    private fun security(
        item: String?,
        unlockExit: Int = 0,
        readExit: Int = 0,
    ): Path =
        Files.createTempFile(root, "fake-security-", "").also { script ->
            val read =
                when {
                    readExit != 0 -> "echo 'security: it broke' >&2; exit $readExit"
                    item != null -> "printf '%s\\n' '$item'; exit 0"
                    else -> "echo 'security: The specified item could not be found in the keychain.' >&2; exit 44"
                }
            script.writeText(
                """
                |#!/bin/sh
                |if [ "${'$'}1" = unlock-keychain ]; then exit $unlockExit; fi
                |if [ "${'$'}3" = "$service" ]; then $read; fi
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
        gitVersion: String? = "git version 1.0",
    ): DoctorMachine =
        DoctorMachine(
            javaVersion = "$javaFeature.0.1",
            javaFeature = javaFeature,
            javaHome = install.resolve("runtime"),
            installHome = install,
            tool = { name -> if (name in tools) Path.of("/usr/bin/$name") else null },
            toolVersion = { path -> if (path.fileName.toString() == "git") gitVersion else "${path.fileName} version 1.0" },
            freeBytes = { freeBytes },
        )

    /** What GitHub says of the base branch, with no request sent unless [readsRules]. */
    private var branchRules: BranchRules = BranchRules.Unreadable("no request in this test")
    private var readsRules = false
    private var failure: Exception? = null

    private fun CliktCommandTestResult.part(name: String): String =
        stdout.lines().firstOrNull { it.drop(PART_WIDTH).startsWith("$name:") } ?: kotlin.test.fail("no part $name in\n$output")

    private fun doctor(
        vararg args: String,
        machine: DoctorMachine = machine(),
        env: Map<String, String> = emptyMap(),
        security: Path = security(itemExists = true),
        osName: String = "Mac OS X",
        cwd: Path = fixture.projectDir,
        keychain: Path = keychainFile,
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
                keychain = KeychainSecrets(security = security, env = processEnv, file = keychain),
                osName = osName,
            )
        val rules = { _: WorkflowFile, _: String, _: (Map<String, String>) -> Unit -> failure?.let { throw it } ?: branchRules }
        val command = if (readsRules) DoctorCommand(host, { machine }) else DoctorCommand(host, { machine }, branchRules = rules)
        return command.test(args.toList())
    }

    private fun CliktCommandTestResult.line(name: String): String =
        stdout.lines().firstOrNull { it.drop(STATUS_WIDTH).startsWith("$name:") } ?: kotlin.test.fail("no line $name in\n$output")

    private fun withPullRequestToken(
        token: String,
        more: String = "allow_classic_token: true",
    ) {
        fixture.writeWorkflow(
            extra =
                """
                |kinds:
                |  code:
                |    delivery:
                |      pull_request:
                |        repo: acme/widgets
                |        token: $token
                |        $more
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
        assertContains(result.stdout, "\nEvery check passed.\nWhat is on in this project:\non       Issues: ")
    }

    @Test
    fun `the parts come last, after the summary, and change neither it nor the exit code`() {
        withPullRequestToken("\$LOOP_DOCTOR_TOKEN")
        TestRepo(fixture.projectDir, fixture.homeDir).also {
            it.init(seed = false)
            it.git("remote", "add", "origin", "git@github.com:acme/widgets.git")
        }
        branchRules = BranchRules.Read(emptySet())

        val passed = doctor(env = mapOf("LOOP_DOCTOR_TOKEN" to value))
        val failed = doctor()

        assertEquals(0, passed.statusCode, passed.output)
        assertEquals(1, failed.statusCode, failed.output)
        assertContains(passed.stdout, "\nNo check failed, 1 warning.\nWhat is on in this project:\n")
        assertContains(failed.stdout, "\n2 checks failed.\nWhat is on in this project:\n")
        for (result in listOf(passed, failed)) {
            val names =
                result.stdout
                    .substringAfter("this project:\n")
                    .trimEnd()
                    .lines()
                    .map { it.drop(PART_WIDTH).substringBefore(':') }
            assertEquals(
                listOf("Issues", "Sandbox", "Checks", "Issue criteria", "Test guards", "Pull request", "Merge risk", "CI wait") +
                    listOf("Auto merge", "Branch rules"),
                names,
                result.output,
            )
            assertTrue(result.part("Branch rules").startsWith("off "), result.output)
        }
    }

    @Test
    fun `a failure while the parts are read hides no check, and shows no message`() {
        withPullRequestToken("\$LOOP_DOCTOR_TOKEN")
        failure = IllegalStateException(value)

        val result = doctor(env = mapOf("LOOP_DOCTOR_TOKEN" to value))

        assertContains(result.stdout, "ok    git: ")
        assertContains(result.stdout, "this project:\nunknown  All parts: Loop could not read them, IllegalStateException\n")
        assertFalse(value in result.output, result.output)
    }

    @Test
    fun `a workflow that does not load has one line, and no workflow has none`() {
        fixture.workflow.writeText("---\ntracker: [\n---\n")
        val broken = doctor()
        Files.delete(fixture.workflow)
        val none = doctor()

        assertEquals(1, broken.statusCode, broken.output)
        assertEquals(
            listOf("unknown  All parts: the workflow does not load. Fix: fix the workflow line first."),
            broken.stdout
                .substringAfter("What is on in this project:\n")
                .trimEnd()
                .lines(),
        )
        assertTrue(none.stdout.trimEnd().endsWith("Every check passed."), none.output)
    }

    /** Loop's guards and pull request on a git project whose base branch `main` is checked out, with an auto merge by [reviewer]. */
    private fun autoMergeProject(
        reviewer: String = "claude-sonnet-5-5",
        more: String = "",
    ) {
        fixture.writeWorkflow(
            extra =
                """
                |$more
                |kinds:
                |  code:
                |    delivery:
                |      policy: auto
                |      auto_merge: { enabled: true }
                |      risk: { reviewer: $reviewer }
                |      on_delivered: { move_to: done }
                |      pull_request:
                |        repo: acme/widgets
                |        token: ${'$'}LOOP_DOCTOR_TOKEN
                |        allow_classic_token: true
                |        merge: { method: merge, ci: actions, ci_no_run: pass }
                |    verify:
                |      guards: { protect: [WORKFLOW.md], deny: [deleted_tests, added_skips, weaker_assertions] }
                |      checks:
                |        - { type: command, run: "true" }
                """.trimMargin().trimStart(),
        )
        val repo = TestRepo(fixture.projectDir, fixture.homeDir)
        repo.init(seed = false)
        fixture.projectDir.resolve("WidgetTest.kt").writeText("class WidgetTest {\n    @Test\n    fun works() {}\n}\n")
        repo.git("add", "WidgetTest.kt")
        repo.commit("Add a test")
        repo.git("branch", "-M", "main")
    }

    @Test
    fun `the parts use the sandbox refusal of loop run`() {
        fixture.writeWorkflow(extra = "kinds:\n" + guardedKind("code", null), sandbox = "seatbelt", git = "hooks")
        project("WidgetTest.kt" to "class WidgetTest {\n    @Test\n    fun works() {}\n}\n")

        val result = doctor()

        assertContains(result.part("Sandbox"), "off      Sandbox: loop run does not start, sandbox.kind is seatbelt, and workspace.git is")
        assertEquals("off      Auto merge: loop run does not start. Fix: fix the Sandbox line first.", result.part("Auto merge"))
        assertContains(doctor(osName = "Linux").part("Sandbox"), "so loop run does not start. The sandbox is macOS only for now")
    }

    @Test
    fun `tests that only the guards of another kind miss are not in the line of the code kind`() {
        withGuards(guardedKind("code", "- python"), guardedKind("docs", null))
        project("tests/test_calc.py" to "def test_adds():\n    assert 1 + 1 == 2\n")

        val result = doctor()

        assertContains(result.guardLines().joinToString("\n"), "Add python to kinds.docs.verify.guards.languages", ignoreCase = true)
        assertEquals(
            "on       Test guards: a lost, skipped or weakened test is refused when Loop can read the change, 1 python test found",
            result.part("Test guards"),
        )
    }

    @Test
    fun `the parts read the tests, the remotes, the reviewer and the workflow files of the project`() {
        autoMergeProject()
        val bin = root.resolve("reviewer-bin").createDirectories()
        val env = mapOf("LOOP_DOCTOR_TOKEN" to value, "PATH" to "$bin:/usr/bin:/bin")

        val before = doctor(env = env)

        assertContains(
            before.part("Test guards"),
            "on       Test guards: a lost, skipped or weakened test is refused when Loop can read the change, 1 kotlin test found",
        )
        assertContains(before.part("Pull request"), "no git remote origin")
        assertContains(before.part("Merge risk"), "off      Merge risk: its command claude cannot be found. Fix: install Claude Code")
        assertContains(before.part("CI wait"), "off      CI wait: Loop finds no workflow file")
        assertContains(before.part("Auto merge"), "Fix: fix the Pull request line first.")

        TestRepo(fixture.projectDir, fixture.homeDir).git("remote", "add", "origin", "git@github.com:acme/widgets.git")
        val workflows = fixture.projectDir.resolve(".github/workflows").createDirectories()
        workflows.resolve("build.yml").writeText("on: pull_request\n")
        bin.resolve("claude").also {
            it.writeText("#!/bin/sh\n")
            it.setPosixFilePermissions(permissions("rwx------"))
        }
        val after = doctor(env = env)

        assertContains(after.part("Pull request"), "on       Pull request: Loop opens it on acme/widgets, into main")
        assertContains(after.part("Merge risk"), "on       Merge risk: claude-sonnet-5-5")
        assertContains(after.part("CI wait"), "on       CI wait: a merge waits for the GitHub Actions runs, build.yml here")
        assertTrue(after.part("Auto merge").startsWith("on "), after.output)

        TestRepo(fixture.projectDir, fixture.homeDir).git("checkout", "-q", "-b", "other")
        assertContains(doctor(env = env).part("CI wait"), "unknown  CI wait: main is not checked out here")
    }

    @Test
    fun `the branch rules are read with the token, which no line shows, and are unknown without it`() {
        val authorizations = Collections.synchronizedList(mutableListOf<String?>())
        val github = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        github.createContext("/") { exchange ->
            authorizations += "${exchange.requestURI.path} ${exchange.requestHeaders.getFirst("Authorization")}"
            val body = """[{"type":"pull_request"},{"type":"non_fast_forward"},{"type":"deletion"}]""".toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        github.start()
        try {
            readsRules = true
            keychainFileExists()
            withPullRequestToken("keychain:$service", "api_url: \"http://127.0.0.1:${github.address.port}\"")

            val read = doctor()
            val missing = doctor(security = security(itemExists = false))

            assertEquals(
                "on       Branch rules: main needs a pull request, and refuses a force push and a deletion",
                read.part("Branch rules"),
            )
            assertEquals(listOf<String?>("/repos/acme/widgets/rules/branches/main Bearer $value"), authorizations.toList())
            assertTrue(missing.part("Branch rules").startsWith("unknown  Branch rules: "), missing.output)
            for (result in listOf(read, missing)) assertFalse(value in result.output, result.output)
        } finally {
            github.stop(0)
        }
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
        assertTrue("No check failed, 1 warning." in low.stdout.lines(), low.output)
        assertEquals(1, full.statusCode, full.output)
        assertTrue(full.line("disk").startsWith("fail  disk: 0.5 GB free under "), full.output)
    }

    @Test
    fun `Loop-446 a git older than 2_45_0 fails the git line of a clone workflow, naming the minimum and the fix`() {
        fixture.writeWorkflow(git = "clone")
        TestRepo(fixture.projectDir, fixture.homeDir).init(seed = false)

        val result = doctor(machine = machine(gitVersion = "git version 2.43.0"))

        assertEquals(1, result.statusCode, result.output)
        assertEquals(
            "fail  git: git version 2.43.0 at /usr/bin/git, under 2.45.0, the minimum of clone workspaces, which turn lazy fetch " +
                "off. Fix: install git 2.45.0 or later and put it first on the PATH of the shell that starts loop run.",
            result.line("git"),
        )
    }

    @Test
    fun `Loop-446 git 2_45_0 exactly passes the git line of a clone workflow, naming the minimum`() {
        fixture.writeWorkflow(git = "clone")
        TestRepo(fixture.projectDir, fixture.homeDir).init(seed = false)

        val result = doctor(machine = machine(gitVersion = "git version 2.45.0"))

        assertEquals("ok    git: git version 2.45.0 at /usr/bin/git, 2.45.0 or later as clone workspaces need", result.line("git"))
        assertTrue(result.line("workflow").startsWith("ok    workflow: "), result.output)
    }

    @Test
    fun `Loop-446 a git version the doctor cannot read only warns in clone mode, and the workflow line decides`() {
        fixture.writeWorkflow(git = "clone")
        TestRepo(fixture.projectDir, fixture.homeDir).init(seed = false)

        for (version in listOf("warning: something first", null)) {
            val result = doctor(machine = machine(gitVersion = version))

            assertEquals(0, result.statusCode, result.output)
            val line = result.line("git")
            assertTrue(line.startsWith("warn  git: ${version ?: "no version"} at /usr/bin/git, a version the doctor cannot read"), line)
            assertContains(line, "clone workspaces need 2.45.0 or later")
            assertTrue(result.line("workflow").startsWith("ok    workflow: "), result.output)
        }
    }

    @Test
    fun `Loop-446 an older git does not take over the fix of a workflow that fails for another reason`() {
        // m5-20: the startup preflight refuses a workflow with no sandbox block, before the clone checks.
        fixture.writeWorkflow(git = "clone", sandbox = null)
        TestRepo(fixture.projectDir, fixture.homeDir).init(seed = false)

        val result = doctor(fixture.workflow.toString(), machine = machine(gitVersion = "git version 2.43.0"))

        assertEquals(1, result.statusCode, result.output)
        assertTrue(result.line("git").startsWith("fail  git: "), result.output)
        val line = result.line("workflow")
        assertContains(line, "sandbox")
        assertContains(line, "Fix: edit ${fixture.workflow.toRealPath()} as the message says.")
    }

    @Test
    fun `Loop-446 with workspace git hooks an older git keeps the plain git line`() {
        val result = doctor(machine = machine(gitVersion = "git version 2.43.0"))

        assertEquals(0, result.statusCode, result.output)
        assertEquals("ok    git: git version 2.43.0 at /usr/bin/git", result.line("git"))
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
        assertEquals("LOOP_JAVA_HOME", javaSource(other, install, other.toString(), other.toString()))
        assertEquals("PATH", javaSource(other, install, null))
        assertEquals("PATH", javaSource(other, null, runtime.toString()))
    }

    @Test
    fun `a keychain file that does not unlock fails with its reason alone, no init`() {
        keychainFileExists()
        withPullRequestToken("keychain:$service")

        for (unlockExit in listOf(49, 51)) {
            val result = doctor(security = security(item = value, unlockExit = unlockExit))

            assertEquals(1, result.statusCode, result.output)
            val line = result.line("keychain:$service")
            assertTrue(line.startsWith("fail  keychain:$service: "), result.output)
            assertContains(line, "Loop's keychain file $keychainFile")
            assertFalse(line.contains("Fix:"), line)
        }
    }

    @Test
    fun `a relative keychain path fails with its reason alone, no init`() {
        withPullRequestToken("keychain:$service")

        val result = doctor(keychain = Path.of("relative.keychain-db"))

        val line = result.line("keychain:$service")
        assertTrue(line.startsWith("fail"), result.output)
        assertContains(line, "must be an absolute path")
        assertFalse(line.contains("Fix:"), line)
    }

    @Test
    fun `a keychain read that security fails gives no keychain set fix`() {
        keychainFileExists()
        withPullRequestToken("keychain:$service")

        val result = doctor(security = security(item = value, readExit = 36))

        assertEquals(1, result.statusCode, result.output)
        val line = result.line("keychain:$service")
        assertTrue(line.startsWith("fail"), result.output)
        assertContains(line, "security exited with 36")
        assertFalse(line.contains("loop keychain set"), line)
        assertFalse(line.contains("loop keychain init"), line)
    }

    @Test
    fun `a keychain value that starts with a dollar fails the secret line, with loop keychain set as its fix`() {
        keychainFileExists()
        withPullRequestToken("keychain:$service")

        val result = doctor(security = security(item = "\$OTHER_TOKEN"))

        assertEquals(1, result.statusCode, result.output)
        val line = result.line("keychain:$service")
        assertTrue(line.startsWith("fail  keychain:$service: starts with \$"), result.output)
        assertContains(line, "Fix: run loop keychain set $service")
        assertContains(result.line("workflow"), "Fix: fix the secret lines above first.")
    }

    @Test
    fun `a short secret warns that Loop does not redact it, from a NAME or the Keychain`() {
        withPullRequestToken("\$LOOP_DOCTOR_TOKEN")
        val fromEnv = doctor(env = mapOf("LOOP_DOCTOR_TOKEN" to "abc"))

        keychainFileExists()
        withPullRequestToken("keychain:$service")
        val fromKeychain = doctor(security = security(item = "abc"))

        assertTrue(fromEnv.line("\$LOOP_DOCTOR_TOKEN").startsWith("warn  \$LOOP_DOCTOR_TOKEN: "), fromEnv.output)
        assertContains(fromEnv.line("\$LOOP_DOCTOR_TOKEN"), "under 4 characters, so Loop does not redact it")
        assertTrue(fromKeychain.line("keychain:$service").startsWith("warn  keychain:$service: "), fromKeychain.output)
        assertContains(fromKeychain.line("keychain:$service"), "under 4 characters, so Loop does not redact it")
    }

    @Test
    fun `a short Anthropic key the workflow does not name still warns, as loop run does`() {
        val result = doctor(env = mapOf("ANTHROPIC_API_KEY" to "abc"))

        assertEquals(0, result.statusCode, result.output)
        assertContains(result.line("\$ANTHROPIC_API_KEY"), "warn  \$ANTHROPIC_API_KEY: ")
        assertContains(result.line("\$ANTHROPIC_API_KEY"), "under 4 characters, so Loop does not redact it")
    }

    @Test
    fun `a key that Loop does not read warns, the budgets first, so the doctor does not say that every check passed`() {
        fixture.writeWorkflow(
            extra =
                """
                |exporters:
                |  otel:
                |    endpoint: http://127.0.0.1:9
                |    endpont: http://127.0.0.1:9
                |retries:
                |  max_attempt: 2
                |budgets:
                |  per_dy_usd: 20
                """.trimMargin(),
        )

        val result = doctor()

        assertEquals(0, result.statusCode, result.output)
        assertFalse("Every check passed." in result.output, result.output)
        assertTrue(result.line("workflow").startsWith("warn  workflow: "), result.output)
        assertContains(
            result.line("workflow"),
            "with warnings: budgets.per_dy_usd is not a key of budgets, Loop ignores it (did you mean per_day_usd?); " +
                "retries.max_attempt is not a key of retries, Loop ignores it (did you mean max_attempts?); " +
                "exporters.otel.endpont is not a key of the otel exporter, Loop ignores it (did you mean endpoint?). Fix: edit ",
        )
    }

    @Test
    fun `each NAME of an exporter section gets a line, ok when set`() {
        fixture.writeWorkflow(
            extra =
                """
                |exporters:
                |  otel:
                |    endpoint: http://127.0.0.1:9
                |    headers:
                |      Authorization: ${'$'}LOOP_OTEL_TOKEN
                """.trimMargin(),
        )

        val set = doctor(env = mapOf("LOOP_OTEL_TOKEN" to value))
        val unset = doctor()

        assertEquals("ok    \$LOOP_OTEL_TOKEN: is set", set.line("\$LOOP_OTEL_TOKEN"), set.output)
        assertFalse(set.output.contains(value), set.output)
        assertEquals(1, unset.statusCode, unset.output)
        assertTrue(unset.line("\$LOOP_OTEL_TOKEN").startsWith("fail  \$LOOP_OTEL_TOKEN: is not set"), unset.output)
    }

    @Test
    fun `when the workflow does not load, a pull request keychain token still gets a line`() {
        keychainFileExists()
        fixture.writeWorkflow(
            extra =
                """
                |agent:
                |  max_turns: many
                |kinds:
                |  code:
                |    delivery:
                |      pull_request:
                |        repo: acme/widgets
                |        token: keychain:$service
                """.trimMargin(),
        )

        val result = doctor()

        assertEquals(1, result.statusCode, result.output)
        assertTrue(result.line("keychain:$service").startsWith("ok    keychain:$service: is in "), result.output)
        assertTrue(result.line("workflow").startsWith("fail"), result.output)
    }

    /** An extra GitHub tracker at [apiUrl], with [token] and the [more] provider lines. */
    private fun withGitHubTracker(
        token: String,
        apiUrl: String = "http://127.0.0.1:9",
        more: String = "",
    ) {
        fixture.writeWorkflow(
            extra =
                "trackers:\n" +
                    "  - id: gh\n" +
                    "    kind: github\n" +
                    "    provider:\n" +
                    "      repo: octocat/Hello-World\n" +
                    "      token: $token\n" +
                    "      api_url: $apiUrl\n" +
                    "      allow_classic_token: true\n" +
                    more +
                    "    required_labels: [gh-ready]\n",
        )
    }

    @Test
    fun `a tracker that does not answer fails its line, and a missing gh warns`() {
        withGitHubTracker("\$LOOP_GH_TOKEN")

        val result = doctor(env = mapOf("LOOP_GH_TOKEN" to value))

        assertEquals(1, result.statusCode, result.output)
        assertTrue(result.line("gh").startsWith("warn  gh: not found on the PATH. Fix: install gh"), result.output)
        val tracker = result.line("tracker gh")
        assertTrue(tracker.startsWith("fail  tracker gh: the github tracker did not answer: "), result.output)
        assertContains(tracker, "Fix: check its token, its settings and the network, then run loop doctor again.")
        assertTrue(result.line("tracker default").startsWith("ok"), result.output)
        assertFalse(result.output.contains(value), result.output)
    }

    /**
     * Loop-497: a GitHub tracker `gh` on [github], the recorded issue 26 served with the association it was given, its
     * token from `$LOOP_GH_TOKEN`, or posting as a GitHub App with the key of `$APP_KEY` when [app].
     */
    private fun withRecordedGitHubTracker(
        github: RecordedGitHubIssue,
        app: Boolean = false,
        approver: String = "octocat",
    ) {
        val auth =
            if (app) {
                "      app_client_id: Iv23liLoop497\n      app_private_key: \$APP_KEY\n"
            } else {
                "      token: \$LOOP_GH_TOKEN\n      allow_classic_token: true\n"
            }
        fixture.writeWorkflow(
            extra =
                "trackers:\n" +
                    "  - id: gh\n" +
                    "    kind: github\n" +
                    "    provider:\n" +
                    "      repo: octocat/Hello-World\n" +
                    "      api_url: ${github.apiUrl}\n" +
                    auth +
                    "    required_labels: [gh-ready]\n" +
                    (if (app) "channel:\n  approvers: [$approver]\n" else ""),
        )
    }

    /** A PKCS#8 RSA private key in PEM, the key of a GitHub App. */
    private fun appKey(): String {
        val key =
            java.security.KeyPairGenerator
                .getInstance("RSA")
                .apply { initialize(2048) }
                .generateKeyPair()
                .private
        val body =
            java.util.Base64
                .getMimeEncoder(64, "\n".toByteArray())
                .encodeToString(key.encoded)
        return "-----BEGIN PRIVATE KEY-----\n$body\n-----END PRIVATE KEY-----\n"
    }

    @Test
    fun `Loop-497 an issue by an untrusted author warns with the count, the association and both fixes, exit 0`() {
        RecordedGitHubIssue(association = "CONTRIBUTOR").use { github ->
            withRecordedGitHubTracker(github)

            val result = doctor(env = mapOf("LOOP_GH_TOKEN" to value))

            assertEquals(0, result.statusCode, result.output)
            assertEquals(
                "warn  tracker gh: the github tracker answered, 1 issue in its active states, and loop run skips 1 of them " +
                    "as untrusted_author (CONTRIBUTOR), GitHub giving their authors the association CONTRIBUTOR. " +
                    "Fix: make the authors' organization membership public on the organization's People page, or add " +
                    "CONTRIBUTOR to trackers[0].provider.trusted_associations, then restart loop run, since a change under " +
                    "trackers[0].provider waits for a restart.",
                result.line("tracker gh"),
            )
            assertFalse(result.line("tracker gh").contains("GitHub App"), result.output)
        }
    }

    @Test
    fun `Loop-497 for a tracker that posts as a GitHub App, the warning names the private membership cause`() {
        RecordedGitHubIssue(association = "CONTRIBUTOR").use { github ->
            withRecordedGitHubTracker(github, app = true)

            val result = doctor(env = mapOf("APP_KEY" to appKey()))

            assertEquals(0, result.statusCode, result.output)
            val tracker = result.line("tracker gh")
            assertTrue(tracker.startsWith("warn  tracker gh: the github tracker answered, 1 issue in its active states, "), result.output)
            assertContains(
                tracker,
                "untrusted_author (CONTRIBUTOR), GitHub giving their authors the association CONTRIBUTOR. " +
                    "This tracker posts as a GitHub App, which cannot see a private organization membership, so GitHub " +
                    "reports such a member as CONTRIBUTOR. Fix: add the authors to channel.approvers, which also lets them " +
                    "approve results, make the authors' organization membership public",
            )
            assertContains(
                tracker,
                "add CONTRIBUTOR to trackers[0].provider.trusted_associations, then restart loop run, since these changes wait for a restart.",
            )
        }
    }

    @Test
    fun `Loop-640 the issue of an approver is trusted once Loop posts as a GitHub App, so nothing warns`() {
        RecordedGitHubIssue(association = "CONTRIBUTOR").use { github ->
            withRecordedGitHubTracker(github, app = true, approver = "nprasath002")

            val result = doctor(env = mapOf("APP_KEY" to appKey()))

            assertEquals(0, result.statusCode, result.output)
            assertTrue(result.line("tracker gh").startsWith("ok"), result.output)
        }
    }

    @Test
    fun `Loop-497 with no issue by an untrusted author the tracker line stays as it is`() {
        RecordedGitHubIssue(association = "MEMBER").use { github ->
            withRecordedGitHubTracker(github)

            val result = doctor(env = mapOf("LOOP_GH_TOKEN" to value))

            assertEquals(0, result.statusCode, result.output)
            assertEquals(
                "ok    tracker gh: the github tracker answered, 1 issue in its active states",
                result.line("tracker gh"),
            )
        }
    }

    @Test
    fun `Loop-518 a required label missing on the repository warns with the label and the fix, exit 0`() {
        RecordedGitHubIssue(repoLabels = emptySet()).use { github ->
            withRecordedGitHubTracker(github)

            val result = doctor(env = mapOf("LOOP_GH_TOKEN" to value))

            assertEquals(0, result.statusCode, result.output)
            assertEquals(
                "warn  tracker gh labels: the label gh-ready of trackers[0].required_labels does not exist on " +
                    "octocat/Hello-World, so loop run picks up no issue of this tracker. Fix: create gh-ready on the " +
                    "repository, then put it on the issues Loop should work.",
                result.line("tracker gh labels"),
            )
            assertEquals(
                "ok    tracker gh: the github tracker answered, 1 issue in its active states",
                result.line("tracker gh"),
            )
        }
    }

    @Test
    fun `Loop-518 with every required label on the repository the labels line is ok`() {
        RecordedGitHubIssue().use { github ->
            withRecordedGitHubTracker(github)

            val result = doctor(env = mapOf("LOOP_GH_TOKEN" to value))

            assertEquals(0, result.statusCode, result.output)
            assertEquals(
                "ok    tracker gh labels: every label of trackers[0].required_labels exists on octocat/Hello-World: gh-ready",
                result.line("tracker gh labels"),
            )
            assertFalse(result.output.contains("does not exist"), result.output)
        }
    }

    @Test
    fun `Loop-497 only an issue blocked for its author is counted, with the association its reason names`() {
        fun issue(
            number: Int,
            blockedReason: String?,
        ) = loop.api.Issue(
            id = "$number",
            identifier = "gh:$number",
            title = "Issue $number",
            state = "open",
            priority = null,
            labels = emptyList(),
            blockedBy = emptyList(),
            description = null,
            createdAt = null,
            blockedReason = blockedReason,
        )

        assertEquals(
            listOf("CONTRIBUTOR", "missing"),
            untrustedAuthorAssociations(
                listOf(
                    issue(1, null),
                    issue(2, "untrusted_author (CONTRIBUTOR)"),
                    issue(3, "blocker #9 cannot be read"),
                    issue(4, "untrusted_author (missing)"),
                ),
            ),
        )
        assertEquals(emptyList(), untrustedAuthorAssociations(listOf(issue(5, "blocker #9 cannot be read"))))
    }

    @Test
    fun `Loop-469 with channel comments on, a comment reader whose CLI cannot be found warns on its own line`() {
        fixture.writeWorkflow(extra = "channel:\n  comments: true\n")
        val empty = root.resolve("empty").createDirectories()

        val result = doctor(env = mapOf("PATH" to "$empty:/usr/bin:/bin"))

        val line = result.line("channel.reader")
        assertTrue(line.startsWith("warn  channel.reader: channel.reader is claude-haiku-4-5, but "), result.output)
        assertContains(line, "loop approve or loop send-back")
        assertContains(line, "Fix: install its CLI as the message says")
    }

    @Test
    fun `Loop-469 with channel comments on, a comment reader whose CLI is found passes, and with it off there is no line`() {
        fixture.writeWorkflow(extra = "channel:\n  comments: true\n")
        val bin = root.resolve("bin").createDirectories()
        bin.resolve("claude").writeText("#!/bin/sh\nexit 0\n")
        bin.resolve("claude").setPosixFilePermissions(permissions("rwxr-xr-x"))

        val on = doctor(env = mapOf("PATH" to "$bin:/usr/bin:/bin"))

        assertEquals("ok    channel.reader: claude-haiku-4-5 runs through claude", on.line("channel.reader"))

        fixture.writeWorkflow(extra = "channel:\n  comments: false\n")
        val off = doctor(env = mapOf("PATH" to "$bin:/usr/bin:/bin"))

        assertFalse(off.stdout.contains("channel.reader"), off.output)
    }

    @Test
    fun `a workflow with warnings passes with a warn line`() {
        withGitHubTracker("\$LOOP_GH_TOKEN", more = "      color: blue\n")

        val result = doctor(env = mapOf("LOOP_GH_TOKEN" to value), machine = machine(tools = setOf("git", "caffeinate", "gh")))

        val line = result.line("workflow")
        assertTrue(line.startsWith("warn  workflow: "), result.output)
        assertContains(line, "passes the startup checks of loop run, with warnings: ")
        assertContains(line, "color")
        assertContains(line, "Fix: edit ${fixture.workflow.toRealPath()} as the warnings say.")
        assertTrue(result.line("gh").startsWith("ok    gh: "), result.output)
    }

    @Test
    fun `Loop-552 an ANDROID_HOME of sandbox_env that names no folder warns with the fix, and one that exists is ok`() {
        fixture.writeWorkflow(sandbox = "seatbelt\n  env:\n    ANDROID_HOME: ~/Library/Android/sdk")

        val missing = doctor()

        val sdk = fixture.homeDir.resolve("Library/Android/sdk")
        val line = missing.line("android sdk")
        assertTrue(line.startsWith("warn  android sdk: "), missing.output)
        assertContains(line, "ANDROID_HOME of sandbox.env is $sdk, which does not exist")
        assertContains(line, "Fix: ")
        assertContains(line, "ANDROID_HOME")

        sdk.createDirectories()
        val found = doctor()
        assertEquals("ok    android sdk: ANDROID_HOME of sandbox.env is $sdk", found.line("android sdk"))
    }

    @Test
    fun `Loop-552 a workflow with no ANDROID_HOME in sandbox_env gets no android sdk line`() {
        val result = doctor()

        assertFalse(result.stdout.contains("android sdk"), result.output)
    }

    /** One kind with the deny guards and [languages], the lines of `guards.languages`, or none when null. */
    private fun guardedKind(
        name: String,
        languages: String?,
        deny: String? = "[deleted_tests, added_skips, weaker_assertions]",
    ): String =
        buildString {
            appendLine("  $name:")
            if (name != "code") appendLine("    match: { label: $name }")
            appendLine("    verify:")
            appendLine("      checks:")
            appendLine("        - { type: command, run: \"true\" }")
            appendLine("      guards:")
            appendLine("        protect: [WORKFLOW.md]")
            deny?.let { appendLine("        deny: $it") }
            languages?.let {
                appendLine("        languages:")
                appendLine(it.trimIndent().prependIndent("          "))
            }
        }.trimEnd()

    private fun withGuards(vararg kinds: String) = fixture.writeWorkflow(extra = "kinds:\n" + kinds.joinToString("\n"))

    private fun project(vararg files: Pair<String, String>) {
        for ((name, text) in files) {
            fixture.projectDir
                .resolve(name)
                .also { it.parent.createDirectories() }
                .writeText(text)
        }
        git("init", "-q")
        git("add", ".")
    }

    private fun git(vararg args: String) {
        val process =
            ProcessBuilder(listOf("git", "-C", fixture.projectDir.toString()) + args)
                .redirectErrorStream(true)
                .apply { environment()["HOME"] = fixture.homeDir.toString() }
                .start()
        val output = process.inputStream.bufferedReader().readText()
        assertEquals(0, process.waitFor(), output)
    }

    private fun CliktCommandTestResult.guardLines(): List<String> = stdout.lines().filter { it.drop(STATUS_WIDTH).startsWith("guards:") }

    private val zig = """- { name: zig, files: ["**/*.zig"], test: '^\s*test\s+"([^"]+)"', line_comment: "//" }"""

    private val zigTests = "src/math.zig" to "test \"adds\" {}\n// test \"off\" {}\ntest \"divides\" {}\n"

    @Test
    fun `the tests the deny guards find for a described language get an ok line, with none for Kotlin and Swift`() {
        withGuards(guardedKind("code", zig))
        project(zigTests)

        val result = doctor()

        assertEquals(0, result.statusCode, result.output)
        assertEquals(listOf("ok    guards: zig, 2 tests in 1 file"), result.guardLines())
    }

    @Test
    fun `Kotlin gets a line without being named once the project has tests of it`() {
        withGuards(guardedKind("code", null))
        project("lib/src/test/kotlin/CalcTest.kt" to "@Test\nfun adds() {}\n")

        assertEquals(listOf("ok    guards: kotlin, 1 test in 1 file"), doctor().guardLines())
    }

    @Test
    fun `kotest gets the line of the tests it reads in place of kotlin`() {
        withGuards(guardedKind("code", "- kotest"))
        project("lib/src/test/kotlin/CalcTest.kt" to "@Test\nfun adds() {}\n")

        assertEquals(listOf("ok    guards: kotest, 1 test in 1 file"), doctor().guardLines())
    }

    @Test
    fun `without a deny guard there is no guards line`() {
        withGuards(guardedKind("code", null, deny = null))
        project("lib/src/test/kotlin/CalcTest.kt" to "@Test\nfun adds() {}\n")

        assertEquals(emptyList(), doctor().guardLines())
    }

    @Test
    fun `a test pattern that finds nothing warns with its key, exit 0`() {
        withGuards(guardedKind("code", "- java\n" + zig.replace("test\\s+", "tests\\s+")))
        project(zigTests, "src/test/java/CalcTest.java" to "@Test void adds() {}\n")

        val result = doctor()

        assertEquals(0, result.statusCode, result.output)
        assertEquals(
            listOf(
                "ok    guards: java, 1 test in 1 file",
                "warn  guards: zig, no test found in 1 file, the test pattern finds nothing. " +
                    "Fix: check kinds.code.verify.guards.languages[1].test.",
            ),
            result.guardLines(),
        )
    }

    @Test
    fun `a named language with files and no test warns, Kotlin too once it is named`() {
        withGuards(guardedKind("code", "- kotlin"))
        project("lib/src/test/kotlin/Helpers.kt" to "fun help() {}\n")

        val line = doctor().guardLines().single()

        assertTrue(line.startsWith("warn  guards: kotlin, no test found in 1 file, the test pattern finds nothing. Fix: "), line)
        assertContains(line, "kinds.code.verify.guards.languages")
    }

    @Test
    fun `a language whose globs match no tracked file warns with the globs`() {
        withGuards(guardedKind("code", "- javascript\n" + zig.replace("**/*.zig", "test/*.zig")))
        project(zigTests)

        val (javascript, custom) = doctor().guardLines()

        assertContains(javascript, "warn  guards: javascript, no file that git tracks matches **/*.test.js, ")
        assertContains(javascript, "Fix: take javascript out of kinds.code.verify.guards.languages, or add its test files to git.")
        assertEquals(
            "warn  guards: zig, no file that git tracks matches test/*.zig. Fix: check kinds.code.verify.guards.languages[1].files, " +
                "and add new test files to git.",
            custom,
        )
    }

    @Test
    fun `a language whose files another one reads first warns with its name`() {
        withGuards(guardedKind("code", """- { name: spec, files: ["**/*Test.kt"], test: "adds" }"""))
        project("lib/src/test/kotlin/CalcTest.kt" to "@Test\nfun adds() {}\n")

        val (kotlin, spec) = doctor().guardLines()

        assertEquals("ok    guards: kotlin, 1 test in 1 file", kotlin)
        assertTrue(spec.startsWith("warn  guards: spec, reads no file, kotlin reads the 1 file it matches first. Fix: "), spec)
    }

    @Test
    fun `a language with no test pattern shows its files and that deleted tests are not read one by one`() {
        withGuards(guardedKind("code", """- { name: zig, files: ["**/*.zig"], skip: "SkipZigTest" }"""))
        project(zigTests)

        assertEquals(
            listOf("ok    guards: zig, 1 file, no test pattern, so deleted tests are not read one by one"),
            doctor().guardLines(),
        )
    }

    @Test
    fun `two kinds with the same language get one line, and a language they describe differently one line each`() {
        withGuards(guardedKind("code", "- java\n$zig"), guardedKind("docs", "- java\n" + zig.replace("test\\s+", "tests\\s+")))
        project(zigTests, "src/test/java/CalcTest.java" to "@Test void adds() {}\n")

        val lines = doctor().guardLines()

        assertEquals(
            listOf(
                "ok    guards: java, 1 test in 1 file",
                "ok    guards: zig of kinds.code, 2 tests in 1 file",
                "warn  guards: zig of kinds.docs, no test found in 1 file, the test pattern finds nothing. " +
                    "Fix: check kinds.docs.verify.guards.languages[1].test.",
            ),
            lines,
        )
    }

    @Test
    fun `two kinds with the same wrong pattern get one line whose fix names the key of each`() {
        val wrong = zig.replace("test\\s+", "tests\\s+")
        withGuards(guardedKind("code", wrong), guardedKind("docs", "- java\n$wrong"))
        project(zigTests, "src/test/java/CalcTest.java" to "@Test void adds() {}\n")

        val line = doctor().guardLines().single { "zig" in it }

        assertEquals(
            "warn  guards: zig, no test found in 1 file, the test pattern finds nothing. " +
                "Fix: check kinds.code.verify.guards.languages[0].test and kinds.docs.verify.guards.languages[1].test.",
            line,
        )
    }

    /** A tracked file over the 16 MiB a check reads, sparse, so it takes no disk. */
    private fun tooLarge(name: String) {
        val file = fixture.projectDir.resolve(name).also { it.parent.createDirectories() }
        RandomAccessFile(file.toFile(), "rw").use { it.setLength(CoreChecks.FILE_MAX + 1) }
    }

    @Test
    fun `a file too large to read is not among the files of the count, and is named`() {
        withGuards(guardedKind("code", zig))
        tooLarge("src/big.zig")
        project(zigTests)

        assertEquals(listOf("ok    guards: zig, 2 tests in 1 of 2 files; src/big.zig cannot be read"), doctor().guardLines())
    }

    @Test
    fun `a Kotlin test file too large to read is named even when Kotlin is not and no test is found`() {
        withGuards(guardedKind("code", null))
        tooLarge("lib/src/test/kotlin/BigTest.kt")
        project("lib/src/test/kotlin/Helpers.kt" to "fun help() {}\n")

        val result = doctor()

        assertEquals(0, result.statusCode, result.output)
        val line = result.guardLines().single()
        assertTrue(line.startsWith("warn  guards: kotlin, no test counted; lib/src/test/kotlin/BigTest.kt cannot be read. Fix: "), line)
    }

    @Test
    fun `a slow test pattern is stopped and warns with its file and its key, exit 0`() {
        withGuards(guardedKind("code", """- { name: slow, files: ["**/*.txt"], test: '(.*a){20}$' }"""))
        project("a/slow.txt" to "a".repeat(40) + "b\n")

        val result = doctor()

        assertEquals(0, result.statusCode, result.output)
        val line = result.guardLines().single()
        assertTrue(line.startsWith("warn  guards: slow, the test pattern is slow on a/slow.txt, stopped after 3 s"), line)
        assertContains(line, "kinds.code.verify.guards.languages[0].test")
    }

    @Test
    fun `outside a git repository one line says the tests are not counted, exit 0`() {
        withGuards(guardedKind("code", zig))

        val result = doctor()

        assertEquals(0, result.statusCode, result.output)
        val line = result.guardLines().single()
        assertTrue(line.startsWith("warn  guards: the tests are not counted, "), line)
        assertContains(line, "not a git repository")
    }

    /** A project whose guards name [base], in a repository with a commit on `main`, and clone workspaces. */
    private fun withBase(
        base: String?,
        vararg kinds: String = arrayOf("code"),
        delivery: String = "",
        git: String = "clone",
    ) {
        fixture.writeWorkflow(
            git = git,
            extra =
                "kinds:\n" +
                    kinds.joinToString("\n") { kind ->
                        guardedKind(kind, null, deny = null) + (base?.let { "\n        base: $it" } ?: "") + delivery
                    },
        )
        project("a.txt" to "a\n")
        commit()
        git("branch", "-M", "main")
    }

    private fun commit() = git("-c", "user.name=t", "-c", "user.email=t@example.com", "commit", "-q", "-m", "one")

    @Test
    fun `a guards base that is a commit of the project gets no line`() {
        withBase("main")

        assertEquals(emptyList(), doctor().guardLines())
    }

    @Test
    fun `a guards base that the project does not have warns with the branch to name, exit 0`() {
        withBase("master")

        val result = doctor(machine = machine(gitVersion = "git version 2.50.0"))

        assertEquals(0, result.statusCode, result.output)
        val folder = fixture.projectDir.toRealPath()
        assertEquals(
            listOf(
                "warn  guards: the base master is not a commit of $folder, so diff_policy cannot run and every issue parks " +
                    "after the agent worked. Fix: set kinds.code.verify.guards.base to a branch of this repository, such as main.",
            ),
            result.guardLines(),
        )
    }

    @Test
    fun `with no guards base written the line is on main, which the guards take, and names the branch that is there`() {
        withBase(null, "code", "docs")
        git("branch", "-M", "trunk")

        val line = doctor().guardLines().single()

        assertTrue(line.startsWith("warn  guards: the base main is not a commit of "), line)
        assertTrue(
            line.endsWith(
                "Fix: set kinds.code.verify.guards.base and kinds.docs.verify.guards.base to a branch of this repository, such as trunk.",
            ),
            line,
        )
    }

    @Test
    fun `a pull request delivery, whose fetched base the checks take, gets no line on the guards base`() {
        withBase(
            "master",
            delivery =
                """
                |
                |    delivery:
                |      pull_request:
                |        repo: acme/widgets
                |        token: keychain:$service
                |        allow_classic_token: true
                """.trimMargin(),
        )

        val result = doctor()

        assertEquals(emptyList(), result.guardLines(), result.output)
    }

    @Test
    fun `workspaces that hooks make get no line on the guards base, which their own git resolves`() {
        withBase("master", git = "hooks")

        assertEquals(emptyList(), doctor().guardLines())
    }

    @Test
    fun `a repository with no commit gets no line on the guards base`() {
        fixture.writeWorkflow(git = "clone", extra = "kinds:\n" + guardedKind("code", null, deny = null))
        project("a.txt" to "a\n")

        assertEquals(emptyList(), doctor().guardLines())
    }

    @Test
    fun `a keychain reference in a tracker provider gets a secret line`() {
        keychainFileExists()
        withGitHubTracker("keychain:$service")

        val found = doctor()
        val missing = doctor(security = security(itemExists = false))

        assertTrue(found.line("keychain:$service").startsWith("ok    keychain:$service: is in "), found.output)
        assertFalse(found.output.contains(value), found.output)
        assertTrue(missing.line("keychain:$service").startsWith("fail"), missing.output)
        assertContains(missing.line("keychain:$service"), "Fix: run loop keychain set $service.")
    }

    @Test
    fun `a hung --version is cut at the limit`() {
        val hung = root.resolve("hung-tool")
        hung.writeText("#!/bin/sh\nsleep 300\n")
        hung.setPosixFilePermissions(permissions("rwx------"))
        val printsThenHangs = root.resolve("slow-tool")
        printsThenHangs.writeText("#!/bin/sh\necho 'slow-tool 2.0'\nsleep 300\n")
        printsThenHangs.setPosixFilePermissions(permissions("rwx------"))
        val env = mapOf("PATH" to "/usr/bin:/bin")

        val started = System.nanoTime()
        val none = DoctorMachine.versionOf(hung, env, timeoutSeconds = 1)
        val printed = DoctorMachine.versionOf(printsThenHangs, env, timeoutSeconds = 1)
        val seconds = (System.nanoTime() - started) / 1_000_000_000.0

        assertEquals(null, none)
        assertEquals("slow-tool 2.0", printed)
        // Each tool sleeps 300 seconds: a read that waited for them would take 600, a busy machine never 60.
        assertTrue(seconds < 60, "took $seconds seconds")
    }

    private companion object {
        const val GB: Long = 1024L * 1024 * 1024

        /** `fail  `, the status column and its padding. */
        const val STATUS_WIDTH = 6

        /** `unknown  `, the state column of a part and its padding. */
        const val PART_WIDTH = 9
    }
}
