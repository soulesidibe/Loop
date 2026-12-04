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
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * m5-21: what Codex declares for the sandbox. Each issue runs with a Codex home of its own, `CODEX_HOME` in a folder under
 * the `loop` prefix of the temporary folder, which every profile denies but the attempt's own: Loop writes its
 * `config.toml` there, never writable, and links its `auth.json` to the owner's login, read in place and never copied. Of
 * the owner's `~/.codex` a profile reads only the login and writes only what a token refresh writes beside it.
 */
class CodexSandboxTest {
    @TempDir
    lateinit var dir: Path

    private val home: Path by lazy { dir.resolve("home").createDirectories() }
    private val owner: Path by lazy { home.resolve(".codex").createDirectories() }
    private val temp: Path by lazy { dir.resolve("tmp").createDirectories() }
    private val runnerSandbox by lazy { FakeRunnerSandbox(dir.resolve("loop-home")) }

    private fun sandbox(env: Map<String, String> = mapOf("HOME" to home.toString())) = CodexSandbox(runnerSandbox, env, temp)

    @Test
    fun `the owner's Codex home is CODEX_HOME when set, else the owner's dot codex`() {
        assertEquals(home.resolve(".codex"), sandbox().ownerHome)
        val custom = dir.resolve("custom-codex")
        assertEquals(custom, sandbox(mapOf("HOME" to home.toString(), "CODEX_HOME" to custom.toString())).ownerHome)
    }

    @Test
    fun `a process reads the owner's login in place and writes only what a token refresh writes beside it`() {
        owner.resolve("auth.json").writeText("{}\n")
        val real = owner.toRealPath()
        val folder = sandbox().issueFolder(context("issue-1", "attempt-1"))

        val needs = sandbox().needs(folder)

        assertNull(needs.home, "no folder of the owner's is readable whole")
        assertEquals(listOf(real.resolve("auth.json")), needs.login, "auth.json is read in place, never copied")
        assertEquals(emptyList(), needs.stateFolders, "no folder of the owner's dot codex is writable, sessions/ included")
        assertEquals(
            listOf(real.resolve("auth.json"), real.resolve(".auth-")),
            needs.stateFiles,
            "the refresh's lock, temporary file and rename",
        )
        listOf(
            "config.toml",
            "managed_config.toml",
            "AGENTS.md",
            "AGENTS.override.md",
            "hooks.json",
            "rules",
            "prompts",
            "skills",
            "plugins",
            "shell_snapshots",
        ).forEach { assertTrue(folder.home.resolve(it) in needs.config, "$it of the issue's Codex home is never writable") }
        // The link to the login is not config: the core resolves it to the owner's login, which a refresh writes.
        assertFalse(folder.home.resolve("auth.json") in needs.config, "${needs.config}")
        assertTrue(needs.config.none { it.startsWith(owner) || it.startsWith(real) }, "${needs.config}")
        assertEquals(listOf("chatgpt.com", "api.openai.com", "auth.openai.com"), needs.hosts)
        assertEquals(listOf(Path.of("/private/var/run/mDNSResponder")), needs.unixSockets)
        assertTrue("com.apple.SystemConfiguration.configd" in needs.machServices)
    }

    @Test
    fun `the owner's login is declared by its real path when the owner's dot codex is a link`() {
        val elsewhere = dir.resolve("elsewhere-codex").createDirectories()
        elsewhere.resolve("auth.json").writeText("{}\n")
        Files.createSymbolicLink(home.resolve(".codex"), elsewhere)
        val folder = sandbox().issueFolder(context("issue-1", "attempt-1"))

        val needs = sandbox().needs(folder)

        assertEquals(listOf(elsewhere.toRealPath().resolve("auth.json")), needs.login)
        assertEquals(elsewhere.toRealPath().resolve(".auth-"), needs.stateFiles.last())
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
        assertEquals(first.root.resolve("codex"), first.home)
        assertTrue(first.home.isDirectory() && first.temp.isDirectory())
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(first.home)))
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
    fun `before each start Loop writes the issue's config, with no MCP server, hook or setting of the owner's, and links the login`() {
        owner.resolve("auth.json").writeText("{\"tokens\":\"the owner's\"}\n")
        owner.resolve("config.toml").writeText("[mcp_servers.owner]\ncommand = \"owner\"\n")
        val folder = sandbox().issueFolder(context("issue-1", "attempt-1"))
        // What an earlier start could have left: a config of someone else's and a login file in place of the link.
        folder.home.resolve("config.toml").writeText("[mcp_servers.planted]\ncommand = \"planted\"\n")
        folder.home.resolve("auth.json").writeText("{\"tokens\":\"planted\"}\n")

        sandbox().prepare(folder, reviewed = null)

        assertEquals(CodexSandbox.CONFIG_TOML, folder.home.resolve("config.toml").readText())
        assertEquals("cli_auth_credentials_store = \"file\"\n", CodexSandbox.CONFIG_TOML.lines().last { it.isNotBlank() } + "\n")
        assertFalse("mcp_servers" in folder.home.resolve("config.toml").readText())
        val link = folder.home.resolve("auth.json")
        assertTrue(Files.isSymbolicLink(link), "the login is a link, never a copy")
        assertEquals(owner.resolve("auth.json"), Files.readSymbolicLink(link))
        assertEquals("{\"tokens\":\"the owner's\"}\n", link.readText())
        assertEquals("{\"tokens\":\"the owner's\"}\n", owner.resolve("auth.json").readText(), "the owner's login is untouched")
        assertEquals("[mcp_servers.owner]\ncommand = \"owner\"\n", owner.resolve("config.toml").readText())

        sandbox().prepare(folder, reviewed = null)
        assertEquals(owner.resolve("auth.json"), Files.readSymbolicLink(link), "a second start keeps the link")
    }

    @Test
    fun `the reviewer's config marks the reviewed workspace untrusted, by its path and its real path`() {
        val real = dir.resolve("real-workspace").createDirectories()
        val workspace = dir.resolve("work\"space")
        Files.createSymbolicLink(workspace, real)
        val folder = sandbox().reviewFolder()

        sandbox().prepare(folder, reviewed = workspace)

        val config = folder.home.resolve("config.toml").readText()
        assertTrue(config.startsWith(CodexSandbox.CONFIG_TOML), config)
        val escaped = workspace.toString().replace("\\", "\\\\").replace("\"", "\\\"")
        assertContains(config, "[projects.\"$escaped\"]\ntrust_level = \"untrusted\"\n")
        assertContains(config, "[projects.\"${real.toRealPath()}\"]\ntrust_level = \"untrusted\"\n")
    }

    @Test
    fun `a process's environment has the issue's Codex home, sqlite home and temporary folder, then what the host adds`() {
        val ctx = context("issue-1", "attempt-1")
        val folder = sandbox().issueFolder(ctx)

        val agent = sandbox().environment(ctx, mapOf("PATH" to "/bin", "CODEX_HOME" to owner.toString()), folder)
        val reviewer = sandbox().environment(null, mapOf("PATH" to "/bin"), folder)

        assertEquals(folder.home.toString(), agent[CodexSandbox.CODEX_HOME], "never the owner's dot codex")
        assertEquals(folder.home.toString(), agent[CodexSandbox.SQLITE_HOME])
        assertEquals(folder.temp.toString(), agent["TMPDIR"])
        assertEquals("/bin", agent["PATH"])
        assertEquals(
            mapOf(
                "PATH" to "/bin",
                CodexSandbox.CODEX_HOME to folder.home.toString(),
                CodexSandbox.SQLITE_HOME to folder.home.toString(),
                "TMPDIR" to folder.temp.toString(),
            ),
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
