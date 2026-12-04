package loop.runner.codex

import loop.api.AttemptContext
import loop.api.AttemptId
import loop.api.FakeRunnerSandbox
import loop.api.Issue
import loop.api.ProjectId
import loop.api.RunId
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createDirectories
import kotlin.io.path.isDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * m5-21: what Codex declares for the sandbox. Its home is the owner's, read in place, with only the state Codex must write
 * writable and none of what it loads at start; its sqlite state and temporary folder go to a folder of the issue's own,
 * under the `loop` prefix of the temporary folder, which every profile denies but the attempt's own.
 */
class CodexSandboxTest {
    @TempDir
    lateinit var dir: Path

    private val home: Path by lazy { dir.resolve("home").createDirectories() }
    private val temp: Path by lazy { dir.resolve("tmp").createDirectories() }
    private val runnerSandbox by lazy { FakeRunnerSandbox(dir.resolve("loop-home")) }

    private fun sandbox(env: Map<String, String> = mapOf("HOME" to home.toString())) = CodexSandbox(runnerSandbox, env, temp)

    @Test
    fun `the Codex home is CODEX_HOME when set, else the owner's dot codex`() {
        assertEquals(home.resolve(".codex"), sandbox().home)
        val custom = dir.resolve("custom-codex")
        assertEquals(custom, sandbox(mapOf("HOME" to home.toString(), "CODEX_HOME" to custom.toString())).home)
    }

    @Test
    fun `the agent reads its login in place and writes only its rollouts, their locks and its installation id in the home`() {
        val codex = home.resolve(".codex")
        val needs = sandbox().needs(agent = true)

        assertEquals(codex, needs.home)
        assertEquals(listOf(codex.resolve("auth.json")), needs.login, "auth.json is read in place, never copied")
        assertEquals(listOf(codex.resolve("sessions"), codex.resolve("thread-writer-locks")), needs.stateFolders)
        assertEquals(listOf(codex.resolve("installation_id")), needs.stateFiles)
        listOf("config.toml", "AGENTS.md", "hooks.json", "rules", "prompts", "skills", "plugins", "shell_snapshots").forEach {
            assertTrue(codex.resolve(it) in needs.config, "$it is config, never writable")
        }
        assertEquals(listOf("chatgpt.com", "api.openai.com", "auth.openai.com"), needs.hosts)
        assertEquals(listOf(Path.of("/private/var/run/mDNSResponder")), needs.unixSockets)
        assertTrue("com.apple.SystemConfiguration.configd" in needs.machServices)
    }

    @Test
    fun `the reviewer writes no folder of the home, only its installation id`() {
        val agent = sandbox().needs(agent = true)
        val reviewer = sandbox().needs(agent = false)

        assertEquals(emptyList(), reviewer.stateFolders)
        assertEquals(agent.stateFiles, reviewer.stateFiles)
        assertEquals(agent.config, reviewer.config)
        assertEquals(agent.login, reviewer.login)
    }

    @Test
    fun `an issue's folder is its own, kept across its attempts, under the loop prefix, mode 0700`() {
        val first = sandbox().issueFolder(context("issue-1", "attempt-1"))
        val again = sandbox().issueFolder(context("issue-1", "attempt-2"))
        val other = sandbox().issueFolder(context("issue-2", "attempt-1"))

        assertEquals(first.root, again.root, "a later attempt resumes the issue's thread")
        assertNotEquals(first.root, other.root)
        assertEquals(temp, first.root.parent)
        assertTrue(
            first.root.fileName
                .toString()
                .startsWith("loop-codex-issue-"),
            "${first.root}",
        )
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(first.root)))
        assertTrue(first.sqlite.isDirectory() && first.temp.isDirectory())
    }

    @Test
    fun `an issue's folder that is a link is refused`() {
        val target = dir.resolve("elsewhere").createDirectories()
        val ctx = context("issue-1", "attempt-1")
        val root = sandbox().issueFolder(ctx).root
        root.toFile().deleteRecursively()
        Files.createSymbolicLink(root, target)

        assertFailsWith<IllegalStateException> { sandbox().issueFolder(ctx) }
    }

    @Test
    fun `a review's folder is new for each review, under the loop prefix`() {
        val first = sandbox().reviewFolder()
        val second = sandbox().reviewFolder()

        assertNotEquals(first.root, second.root)
        assertTrue(
            first.root.fileName
                .toString()
                .startsWith("loop-codex-review-"),
            "${first.root}",
        )
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(first.root)))
    }

    @Test
    fun `the agent's environment has its sqlite home and temporary folder in the issue's folder, then what the host adds`() {
        val ctx = context("issue-1", "attempt-1")
        val folder = sandbox().issueFolder(ctx)

        val agent = sandbox().environment(ctx, mapOf("PATH" to "/bin"), folder)
        val reviewer = sandbox().environment(null, mapOf("PATH" to "/bin"), folder)

        assertEquals(folder.sqlite.toString(), agent[CodexSandbox.SQLITE_HOME])
        assertEquals(folder.temp.toString(), agent["TMPDIR"])
        assertEquals("/bin", agent["PATH"])
        assertEquals(
            mapOf("PATH" to "/bin", CodexSandbox.SQLITE_HOME to folder.sqlite.toString(), "TMPDIR" to folder.temp.toString()),
            reviewer,
        )
    }

    private fun context(
        issue: String,
        attempt: String,
    ): AttemptContext =
        AttemptContext(
            runId = RunId("run-1"),
            projectId = ProjectId("project-1"),
            issue =
                Issue(
                    id = issue,
                    identifier = "c-01",
                    title = "Codex",
                    state = "todo",
                    priority = null,
                    labels = emptyList(),
                    blockedBy = emptyList(),
                    description = null,
                    createdAt = null,
                ),
            attemptId = AttemptId(attempt),
            workspace = dir,
            env = emptyMap(),
        )
}
