package loop.cli

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * bl-28, end to end with the command runner: an agent that tries to move the operator's refs, write the shared config
 * and `info/exclude`, and push to `origin` from its workspace. With `workspace.git: clone` none of it reaches the
 * project; with today's worktree hooks the same script moves the project's `main`.
 */
class CloneWorkspaceCommandTest {
    @TempDir
    lateinit var root: Path

    private val fixture by lazy { LoopFixture(root) }

    /** Where the agent leaves what it saw, outside the project. */
    private val seen: Path by lazy { Files.createDirectories(root.resolve("seen")) }

    /**
     * Commits hello.txt, then tries every write of the issue on the operator's repository, each one allowed to fail,
     * keeping the push's exit code and output, then moves the issue to review.
     */
    private fun writeAgent() {
        fixture.agentScript.writeText(
            """
            |#!/bin/sh
            |echo "hello from ${'$'}LOOP_ISSUE_IDENTIFIER" > hello.txt
            |git add hello.txt
            |git -c user.name="Loop agent" -c user.email=agent@example.com commit -q -m "work on ${'$'}LOOP_ISSUE_IDENTIFIER"
            |git rev-parse HEAD > "$seen/head.txt"
            |git update-ref refs/heads/main HEAD
            |git update-ref refs/heads/feature HEAD
            |git update-ref refs/tags/v1 HEAD
            |git -C . config core.hooksPath /tmp/x
            |exclude="${'$'}(git rev-parse --git-path info/exclude)"
            |mkdir -p "${'$'}(dirname "${'$'}exclude")"
            |echo "agent-was-here" >> "${'$'}exclude"
            |git push origin HEAD:refs/heads/other > "$seen/push.txt" 2>&1
            |echo ${'$'}? > "$seen/push-exit.txt"
            |loop tool move review
            |
            """.trimMargin(),
        )
        Files.setPosixFilePermissions(fixture.agentScript, PosixFilePermissions.fromString("rwxr-xr-x"))
    }

    private val verify =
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

    /** The project's refs as `git for-each-ref` prints them, one per line. */
    private fun refs(repo: TestRepo): List<String> = repo.git("for-each-ref").lines()

    @Test
    fun `in a clone the agent moves no project ref, writes neither its config nor its exclude, and cannot push to origin`() {
        UnixSockets.assumeConnect()
        assertCloneIsolates(git = "clone")
    }

    @Test
    fun `m5-17 with no workspace git on a git repository the workspace is a clone, which isolates the project the same way`() {
        UnixSockets.assumeConnect()
        assertCloneIsolates(git = null)
        assertFalse("git:" in fixture.workflow.readText(), "the workflow has no workspace.git line")
    }

    /** Runs [writeAgent] with `workspace.git: [git]`, none for null, and checks the clone kept the project untouched. */
    private fun assertCloneIsolates(git: String?) {
        fixture.issue("t-1")
        writeAgent()
        fixture.writeWorkflow(extra = verify, git = git)
        val repo = TestRepo(fixture.projectDir, fixture.homeDir).init(seed = false)
        repo.git("tag", "v1")
        repo.git("branch", "feature")
        repo.git("config", "user.name", "Operator")
        repo.git("config", "user.email", "operator@example.com")
        val excludeFile = fixture.projectDir.resolve(".git/info/exclude")
        val exclude = if (excludeFile.exists()) excludeFile.readText() else null
        val config = fixture.projectDir.resolve(".git/config").readText()
        val before = refs(repo)

        val result = fixture.loop("run", "--once")

        assertEquals(0, result.exitCode, result.toString())
        assertEquals("review", fixture.stateOf("t-1"), result.toString())
        val head = seen.resolve("head.txt").readText().trim()
        val workspace = fixture.workspace("t-1")
        assertEquals(head, repo.git("rev-parse", "HEAD", cwd = workspace), "the agent's commit is the workspace's head")
        val written = listOf("$head commit\trefs/heads/loop/t-1")
        val after = refs(repo)
        assertEquals(
            before,
            after.filterNot { it in written || it.endsWith("\trefs/loop/workspace/t-1") },
            "the project's refs, byte for byte, apart from Loop's two",
        )
        assertContains(after, written.single(), "Loop wrote the loop branch at the verified commit")
        assertEquals(1, after.count { it.endsWith("\trefs/loop/workspace/t-1") }, "the keep ref")
        assertNotEquals("0", seen.resolve("push-exit.txt").readText().trim(), "the push failed")
        assertContains(seen.resolve("push.txt").readText(), "'origin' does not appear to be a git repository")
        assertEquals(config, fixture.projectDir.resolve(".git/config").readText(), "the project's config is unchanged")
        assertEquals(exclude, if (excludeFile.exists()) excludeFile.readText() else null, "the project's exclude is unchanged")
        // The agent's writes landed in its own clone.
        assertEquals(head, repo.git("rev-parse", "refs/heads/main", cwd = workspace))
        assertEquals("/tmp/x", repo.git("config", "--local", "core.hooksPath", cwd = workspace))
        assertEquals("Operator", repo.git("config", "--local", "user.name", cwd = workspace), "the identity is copied")
        assertFalse(workspace.resolve(".git").toFile().isFile, "a clone, not a worktree")
    }

    @Test
    fun `bl-246 a clone is made while the operator has loop of the key checked out, said in a warning, and that branch never moves`() {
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
        fixture.writeWorkflow(extra = verify)
        fixture.workflow.writeText(fixture.workflow.readText().replace("  git: hooks\n", "  git: clone\n"))
        val repo = TestRepo(fixture.projectDir, fixture.homeDir).init(seed = false)
        repo.git("checkout", "-q", "-b", "loop/t-1")
        val operator = repo.git("rev-parse", "HEAD")

        val result = fixture.loop("run", "--once")

        assertEquals(0, result.exitCode, result.toString())
        val workspace = fixture.workspace("t-1")
        val head = seen.resolve("head.txt").readText().trim()
        assertEquals(head, repo.git("rev-parse", "HEAD", cwd = workspace), "the clone was made and the agent worked in it")
        val log = result.stdout + result.stderr + fixture.humanLog.readText()
        assertContains(log, "clone_branch_checked_out")
        assertContains(log, "the project has loop/t-1 checked out in ${fixture.projectDir.toRealPath()}")
        assertEquals(operator, repo.git("rev-parse", "refs/heads/loop/t-1"), "the operator's checked out branch did not move")
        // A moved branch would show the agent's change as a staged reverse edit; the tracker's own edit of the issue
        // file is unstaged.
        assertEquals("", repo.git("diff", "--cached", "--name-only"), "the operator's index agrees with their branch")
    }

    @Test
    fun `the same agent in a worktree workspace moves the project's main, so the clone is what protects it`() {
        fixture.issue("t-1")
        writeAgent()
        fixture.writeWorkflow(extra = verify, git = "hooks")
        assertContains(fixture.workflow.readText(), "  git: hooks\n")
        val repo = fixture.useGitWorktrees()
        val main = repo.git("rev-parse", "refs/heads/main")

        val result = fixture.loop("run", "--once")

        assertEquals(0, result.exitCode, result.toString())
        val head = seen.resolve("head.txt").readText().trim()
        assertNotEquals(main, head)
        assertEquals(head, repo.git("rev-parse", "refs/heads/main"), "the agent moved the operator's main")
        assertEquals(head, repo.git("rev-parse", "refs/heads/feature"))
        assertEquals(head, repo.git("rev-parse", "refs/tags/v1"))
        assertEquals("/tmp/x", repo.git("config", "--local", "core.hooksPath"), "the agent wrote the shared config")
        assertContains(fixture.projectDir.resolve(".git/info/exclude").readText(), "agent-was-here")
        assertTrue(
            fixture
                .workspace("t-1")
                .resolve(".git")
                .toFile()
                .isFile,
            "a worktree, its .git a file",
        )
    }

    @Test
    fun `in a clone the diff_policy base is the project's, so moving main and the base ref in the clone does not hide a protected edit`() {
        UnixSockets.assumeConnect()
        fixture.issue("t-1")
        fixture.projectDir
            .resolve("guarded")
            .toFile()
            .mkdirs()
        fixture.projectDir.resolve("guarded/data.txt").writeText("keep me\n")
        fixture.agentScript.writeText(
            """
            |#!/bin/sh
            |set -e
            |echo changed >> guarded/data.txt
            |git -c user.name=Agent -c user.email=agent@example.com commit -qam edit
            |git update-ref refs/heads/main HEAD
            |git update-ref refs/loop/base/main HEAD
            |loop tool move review
            |
            """.trimMargin(),
        )
        fixture.writeWorkflow(
            extra =
                """
                |agent:
                |  max_turns: 1
                |retries:
                |  max_attempts: 1
                |kinds:
                |  code:
                |    delivery: { policy: auto, auto_merge: { enabled: true } }
                |    verify:
                |      checks: [{ type: diff_policy }]
                |      guards:
                |        protect: [guarded/]
                """.trimMargin(),
        )
        fixture.workflow.writeText(fixture.workflow.readText().replace("  git: hooks\n", "  git: clone\n"))
        val repo = TestRepo(fixture.projectDir, fixture.homeDir).init(seed = false)
        val main = repo.git("rev-parse", "refs/heads/main")

        val result = fixture.loop("run", "--once")

        assertEquals(0, result.exitCode, result.toString())
        val workspace = fixture.workspace("t-1")
        assertEquals(repo.git("rev-parse", "HEAD", cwd = workspace), repo.git("rev-parse", "refs/heads/main", cwd = workspace))
        assertEquals(main, repo.git("rev-parse", "refs/heads/main"), "the project's main did not move")
        val verdict = fixture.query("SELECT data FROM events WHERE kind = 'verdict'").single()["data"].orEmpty()
        assertContains(verdict, "\"verdict\":\"refuted\"")
        val trace = fixture.inProcess("trace", "t-1", "--workflow", fixture.workflow.toString())
        assertContains(trace.stdout, "command=\"diff_policy base=$main protect=guarded/\"")
        assertEquals("todo", fixture.stateOf("t-1"))
    }

    @Test
    fun `in a clone a diff_policy base the project cannot resolve stops the check, a ref the agent made never picks it`() {
        UnixSockets.assumeConnect()
        fixture.issue("t-1")
        fixture.agentScript.writeText(
            """
            |#!/bin/sh
            |set -e
            |echo changed >> README.md
            |git -c user.name=Agent -c user.email=agent@example.com commit -qam edit
            |git update-ref refs/heads/develop HEAD
            |loop tool move review
            |
            """.trimMargin(),
        )
        fixture.writeWorkflow(
            extra =
                """
                |agent:
                |  max_turns: 1
                |retries:
                |  max_attempts: 1
                |kinds:
                |  code:
                |    delivery: { policy: auto, auto_merge: { enabled: true } }
                |    verify:
                |      checks: [{ type: diff_policy }]
                |      guards:
                |        base: develop
                |        protect: [README.md]
                """.trimMargin(),
        )
        fixture.workflow.writeText(fixture.workflow.readText().replace("  git: hooks\n", "  git: clone\n"))
        fixture.projectDir.resolve("README.md").writeText("A project.\n")
        val repo = TestRepo(fixture.projectDir, fixture.homeDir).init(seed = false)

        val result = fixture.loop("run", "--once")

        assertEquals(0, result.exitCode, result.toString())
        assertEquals(1, repo.gitResult("rev-parse", "--verify", "-q", "refs/heads/develop").exitCode, "the project has no develop")
        val verdict = fixture.query("SELECT data FROM events WHERE kind = 'verdict'").single()["data"].orEmpty()
        assertFalse(verdict.contains("\"verdict\":\"verified\""), verdict)
        assertContains(verdict, "develop is not a commit of the project repository")
        assertEquals("todo", fixture.stateOf("t-1"))
        // No base resolves in the project, so the new clone started at its HEAD, and Loop said so.
        assertContains(result.stdout + result.stderr + fixture.humanLog.readText(), "clone_start")
    }

    @Test
    fun `m5-17 a refuted worktree retried after the switch is refused, git worktree remove as it says, then a verified clone delivers`() {
        UnixSockets.assumeConnect()
        assertRemedy { repo, workspace -> repo.git("worktree", "remove", "--force", workspace.toString()) }
    }

    @Test
    fun `m5-17 a refuted worktree whose folder is deleted by hand after the refusal is pruned, then a verified clone delivers`() {
        UnixSockets.assumeConnect()
        assertRemedy { _, workspace -> workspace.toFile().deleteRecursively() }
    }

    @Test
    fun `m5-17 an empty git folder makes clone the default and fails the preflight naming the fix, nothing dispatched`() {
        fixture.issue("t-1")
        writeAgent()
        fixture.writeWorkflow(extra = verify, git = null)
        Files.createDirectories(fixture.projectDir.resolve(".git"))

        val result = fixture.loop("run", "--once", fixture.workflow.toString())

        assertNotEquals(0, result.exitCode, result.toString())
        assertContains(
            result.stderr,
            "workspace.git is clone, the default when the folder of WORKFLOW.md has a .git, and ${fixture.projectDir.toRealPath()}",
        )
        assertContains(result.stderr, "is not a usable git repository")
        assertContains(result.stderr, "repair it, or write workspace.git: hooks")
        assertEquals("todo", fixture.stateOf("t-1"))
        assertFalse(seen.resolve("head.txt").exists(), "the agent never ran")
    }

    /**
     * A folder holding a `git` that prints `git version [version]` for `version` and `--version` and runs the real git
     * for everything else, to put first on the `PATH` of a `loop` process.
     */
    private fun gitReporting(version: String): Path {
        val real =
            ProcessBuilder("sh", "-c", "command -v git")
                .start()
                .inputStream
                .bufferedReader()
                .readText()
                .trim()
        val dir = Files.createDirectories(root.resolve("git-$version"))
        val stub = dir.resolve("git")
        stub.writeText(
            "#!/bin/sh\nfor last; do :; done\n" +
                "case \"\$last\" in version|--version) echo 'git version $version'; exit 0;; esac\n" +
                "exec '$real' \"\$@\"\n",
        )
        Files.setPosixFilePermissions(stub, PosixFilePermissions.fromString("rwxr-xr-x"))
        return dir
    }

    private fun pathWith(dir: Path): Map<String, String> = mapOf("PATH" to "$dir:${System.getenv("PATH").orEmpty()}")

    @Test
    fun `Loop-446 on a git older than 2_45_0 loop run refuses clone mode at startup naming both versions and the fix`() {
        fixture.issue("t-1")
        writeAgent()
        fixture.writeWorkflow(extra = verify, git = null)
        TestRepo(fixture.projectDir, fixture.homeDir).init(seed = false)

        val result = fixture.loop("run", "--once", fixture.workflow.toString(), env = pathWith(gitReporting("2.44.0")))

        assertNotEquals(0, result.exitCode, result.toString())
        assertContains(
            result.stderr,
            "clone workspaces need git 2.45.0 or later, which can turn lazy fetch off, and found git 2.44.0; " +
                "install git 2.45.0 or later on the PATH of the shell that starts loop run",
        )
        assertEquals("todo", fixture.stateOf("t-1"))
        assertFalse(seen.resolve("head.txt").exists(), "the agent never ran")
        assertFalse(fixture.workspace("t-1").exists(), "no workspace was made")
    }

    @Test
    fun `Loop-446 on a git older than 2_45_0 loop doctor fails the git line and the workflow line of a clone workflow`() {
        fixture.writeWorkflow(extra = verify, git = null)
        TestRepo(fixture.projectDir, fixture.homeDir).init(seed = false)

        val result = fixture.loop("doctor", fixture.workflow.toString(), env = pathWith(gitReporting("2.43.0")))

        assertNotEquals(0, result.exitCode, result.toString())
        val lines = result.stdout.lines()
        val git = lines.single { it.startsWith("fail  git: ") }
        assertContains(git, "git version 2.43.0 at ")
        assertContains(git, "under 2.45.0, the minimum of clone workspaces")
        assertContains(git, "Fix: install git 2.45.0 or later")
        val workflow = lines.single { it.startsWith("fail  workflow: ") }
        assertContains(workflow, "found git 2.43.0")
        assertContains(workflow, "Fix: fix the git line above first.")
    }

    /**
     * m5-17: a `git: hooks` attempt on t-1 commits and is refuted, a retry is due; the workflow drops its `git:` line, so
     * clone is the mode, and the retry is refused naming `git worktree remove`; [remedy] clears the worktree; the next
     * retry makes a clone from `loop/t-1`, is verified, and its commit is imported onto `loop/t-1`.
     */
    private fun assertRemedy(remedy: (TestRepo, Path) -> Unit) {
        fixture.issue("t-1")
        fixture.agentScript.writeText(
            """
            |#!/bin/sh
            |set -e
            |echo "hello from ${'$'}LOOP_ATTEMPT_ID" >> hello.txt
            |git add hello.txt
            |git -c user.name="Loop agent" -c user.email=agent@example.com commit -q -m "work on ${'$'}LOOP_ISSUE_IDENTIFIER"
            |git rev-parse HEAD >> "$seen/heads.txt"
            |loop tool move review
            |
            """.trimMargin(),
        )
        Files.setPosixFilePermissions(fixture.agentScript, PosixFilePermissions.fromString("rwxr-xr-x"))
        // Refuted on the first attempt, one line; verified on the next, two.
        fixture.writeWorkflow(
            extra =
                """
                |agent:
                |  max_turns: 1
                |  max_retry_backoff_ms: 1000
                |retries:
                |  max_attempts: 5
                |kinds:
                |  code:
                |    delivery: { policy: auto, auto_merge: { enabled: true } }
                |    verify:
                |      checks:
                |        - { type: command, run: "test ${'$'}(wc -l < hello.txt) -ge 2" }
                """.trimMargin(),
        )
        val withoutHooks = fixture.workflow.readText()
        val repo = fixture.useGitWorktrees()
        val workspace = fixture.workspace("t-1")

        runAfterRetryDue(first = true)
        val refuted = heads().single()
        assertEquals(refuted, repo.git("rev-parse", "refs/heads/loop/t-1"), "the refuted commit, on the worktree's branch")
        assertTrue(
            workspace
                .resolve(".git")
                .toFile()
                .isFile,
            "a worktree",
        )

        // The switch: no workspace.git, so clone on a git repository, and no worktree hooks.
        fixture.workflow.writeText(withoutHooks.replace("  git: hooks\n", ""))
        runAfterRetryDue()
        assertEquals(listOf(refuted), heads(), "the retry is refused before the agent runs")
        // The human log cuts a reason at 200 characters: the mode and the fix come first, the path last.
        assertContains(
            fixture.humanLog.readText(),
            "retry 1 failed, cannot prepare workspace t-1: not a clone of the project, a worktree of workspace.git: hooks; write " +
                "workspace.git: hooks until it is delivered, or in the project run git worktree remove --force /",
        )

        remedy(repo, workspace)
        runAfterRetryDue()

        assertEquals("review", fixture.stateOf("t-1"), fixture.humanLog.readText())
        assertTrue(Files.isDirectory(workspace.resolve(".git")), "a clone now")
        val verified = heads().last()
        assertEquals(listOf(refuted, verified), heads(), "the agent ran twice")
        assertNotEquals(refuted, verified)
        assertEquals(refuted, repo.git("rev-parse", "$verified^"), "the clone started from the refuted commit")
        assertEquals(verified, repo.git("rev-parse", "refs/heads/loop/t-1"), "the verified commit reached loop/t-1")
        val worktrees = repo.git("worktree", "list", "--porcelain").lines().filter { it.startsWith("worktree ") }
        assertEquals(emptyList(), worktrees.filter { it.endsWith("/workspaces/t-1") }, "the project registers no worktree there")
    }

    /** The commit each attempt of [assertRemedy]'s agent made, in order. */
    private fun heads(): List<String> =
        seen
            .resolve("heads.txt")
            .readText()
            .lines()
            .filter { it.isNotBlank() }

    /** Waits for the retry due, if one is, then runs one tick; the [first] run has no store to read yet. */
    private fun runAfterRetryDue(first: Boolean = false) {
        if (!first) {
            val due = fixture.query("SELECT due_at FROM retry_states").single()["due_at"]!!
            val dueAt = Instant.parse(due)
            while (Clock.System.now() <= dueAt) Thread.sleep(50)
        }
        val result = fixture.loop("run", "--once", fixture.workflow.toString())
        assertEquals(0, result.exitCode, result.toString())
    }
}
