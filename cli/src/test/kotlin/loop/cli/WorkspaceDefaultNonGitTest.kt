package loop.cli

import loop.core.workflow.WorkflowLoader
import loop.core.workflow.WorkspaceGitMode
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * m5-17: with no `workspace.git`, the default follows the project. A project that is not a git repository keeps
 * `hooks`, and a kind runs as before, the hooks owning the folder. A git repository gets `clone`. Both workflows are
 * written without the fixture's `git: hooks` line.
 */
class WorkspaceDefaultNonGitTest {
    @TempDir
    lateinit var root: Path

    private val fixture by lazy { LoopFixture(root) }

    private val kind =
        """
        |agent:
        |  max_turns: 1
        |kinds:
        |  code:
        |    delivery: { policy: auto, auto_merge: { enabled: true } }
        |    verify:
        |      checks:
        |        - { type: command, run: "test -f hello.txt" }
        """.trimMargin()

    private fun mode(): WorkspaceGitMode = WorkflowLoader(env = emptyMap()).load(fixture.workflow).getOrThrow().workspaceGit

    @Test
    fun `on a project that is not a git repository the default is hooks and a kind runs as today`() {
        UnixSockets.assumeConnect()
        fixture.issue("t-1")
        fixture.writeWorkflow(extra = "hooks:\n  after_create: echo made by the hooks > marker.txt\n$kind", git = null)
        assertFalse("git:" in fixture.workflow.readText(), "no workspace.git line")
        assertFalse(fixture.projectDir.resolve(".git").exists(), "not a git repository")
        assertEquals(WorkspaceGitMode.Hooks, mode())

        val result = fixture.loop("run", "--once")

        assertEquals(0, result.exitCode, result.toString())
        assertEquals("review", fixture.stateOf("t-1"), result.toString())
        val workspace = fixture.workspace("t-1")
        assertEquals("made by the hooks\n", workspace.resolve("marker.txt").readText(), "the hooks own the folder")
        assertTrue(workspace.resolve("hello.txt").exists(), "the agent ran in it")
        assertFalse(workspace.resolve(".git").exists(), "Loop made no clone")
        val started = result.stderr.lines().single { "event=run outcome=started" in it }
        assertTrue("workspace_git=hooks" in started, "the mode in effect: $started")
    }

    @Test
    fun `on a git repository the default is clone`() {
        UnixSockets.assumeConnect()
        val seen = Files.createDirectories(root.resolve("seen"))
        fixture.issue("t-1")
        fixture.agentScript.writeText(
            """
            |#!/bin/sh
            |set -e
            |echo "hello from ${'$'}LOOP_ISSUE_IDENTIFIER" > hello.txt
            |git add hello.txt
            |git -c user.name="Loop agent" -c user.email=agent@example.com commit -q -m "work on ${'$'}LOOP_ISSUE_IDENTIFIER"
            |git rev-parse HEAD > "$seen/head.txt"
            |loop tool move review
            |
            """.trimMargin(),
        )
        Files.setPosixFilePermissions(fixture.agentScript, PosixFilePermissions.fromString("rwxr-xr-x"))
        fixture.writeWorkflow(extra = kind, git = null)
        assertFalse("git:" in fixture.workflow.readText(), "no workspace.git line")
        val repo = TestRepo(fixture.projectDir, fixture.homeDir).init(seed = false)
        val main = repo.git("rev-parse", "refs/heads/main")
        assertEquals(WorkspaceGitMode.Clone, mode())

        val result = fixture.loop("run", "--once")

        assertEquals(0, result.exitCode, result.toString())
        assertEquals("review", fixture.stateOf("t-1"), result.toString())
        val workspace = fixture.workspace("t-1")
        assertTrue(Files.isDirectory(workspace.resolve(".git")), "a clone has its own .git folder, a worktree a file")
        val head = seen.resolve("head.txt").readText().trim()
        assertEquals(head, repo.git("rev-parse", "refs/heads/loop/t-1"), "the verified commit was imported into the project")
        assertTrue(repo.git("for-each-ref", "refs/loop/workspace/t-1").isNotEmpty(), "the keep ref of the clone")
        assertEquals(main, repo.git("rev-parse", "refs/heads/main"), "the project's main never moved")
        val started = result.stderr.lines().single { "event=run outcome=started" in it }
        assertTrue("workspace_git=clone" in started, "the mode in effect: $started")
    }
}
