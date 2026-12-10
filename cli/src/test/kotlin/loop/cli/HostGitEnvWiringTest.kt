package loop.cli

import loop.api.IsolatedGit
import loop.core.verify.WorkspaceFingerprint
import loop.core.verify.WorkspaceFingerprinter
import loop.core.verify.WorkspaceGit
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * Verifies that [RunCommand] and [ReplayCommand] wire `host.rawEnv` into [WorkspaceGit] and [WorkspaceFingerprinter]
 * instead of reading `System.getenv()`, so git honors the [Host]'s `HOME` rather than the outer JVM's.
 */
class HostGitEnvWiringTest {
    @TempDir
    lateinit var root: Path

    private fun homeIgnoring(
        name: String,
        pattern: String,
    ): Path {
        val dir = root.resolve(name).createDirectories()
        val ignoreFile = dir.resolve("global-ignore").also { it.writeText("$pattern\n") }
        val escapedIgnore = ignoreFile.toString().replace("\\", "\\\\").replace("\"", "\\\"")
        dir.resolve(".gitconfig").writeText("[core]\n\texcludesFile = \"$escapedIgnore\"\n")
        return dir
    }

    @Test
    fun `RunCommand passes Host rawEnv to WorkspaceGit and WorkspaceFingerprinter`() {
        val fixture = LoopFixture(root.resolve("run-case").createDirectories())
        val ignoringHome = homeIgnoring("run-ignoring-home", "ignored-by-host.txt")
        val plainHome = root.resolve("run-plain-home").createDirectories()

        fixture.agentScript.writeText(
            """
            |#!/bin/sh
            |set -e
            |echo "scratch" > ignored-by-host.txt
            |mkdir -p .loop
            |echo '{ "status": "done", "summary": "done" }' > .loop/result.json
            |
            """.trimMargin(),
        )
        Files.setPosixFilePermissions(fixture.agentScript, PosixFilePermissions.fromString("rwxr-xr-x"))
        fixture.writeWorkflow(
            extra =
                """
                |kinds:
                |  code:
                |    verify:
                |      checks:
                |        - { type: command, run: "true" }
                """.trimMargin(),
        )
        fixture.issue("t-1")
        fixture.issue("t-2")
        fixture.useGitWorktrees()

        val cleanRun =
            fixture.inProcess(
                "run",
                fixture.workflow.toString(),
                "--once",
                env = mapOf("HOME" to ignoringHome.toString()),
            )
        assertEquals(0, cleanRun.exitCode, cleanRun.toString())
        val firstVerdict =
            fixture
                .query("SELECT data FROM events WHERE kind = 'verdict' AND issue_id = 'default:t-1'")
                .single()["data"]
                .orEmpty()
        assertContains(firstVerdict, ":${WorkspaceFingerprint.EMPTY_HASH}:${WorkspaceFingerprint.EMPTY_HASH}")

        // With a Host HOME whose gitconfig does not ignore the untracked file, the fingerprint sees it.
        val fixture2 = LoopFixture(root.resolve("run-case-2").createDirectories())
        fixture2.agentScript.writeText(fixture.agentScript.toFile().readText())
        Files.setPosixFilePermissions(fixture2.agentScript, PosixFilePermissions.fromString("rwxr-xr-x"))
        fixture2.writeWorkflow(
            extra =
                """
                |kinds:
                |  code:
                |    verify:
                |      checks:
                |        - { type: command, run: "true" }
                """.trimMargin(),
        )
        fixture2.issue("t-1")
        fixture2.useGitWorktrees()
        val dirtyRun =
            fixture2.inProcess(
                "run",
                fixture2.workflow.toString(),
                "--once",
                env = mapOf("HOME" to plainHome.toString()),
            )
        assertEquals(0, dirtyRun.exitCode, dirtyRun.toString())
        val secondVerdict =
            fixture2
                .query("SELECT data FROM events WHERE kind = 'verdict' AND issue_id = 'default:t-1'")
                .single()["data"]
                .orEmpty()
        assertFalse(
            ":${WorkspaceFingerprint.EMPTY_HASH}:${WorkspaceFingerprint.EMPTY_HASH}" in secondVerdict,
            "expected untracked file to change fingerprint under plain HOME: $secondVerdict",
        )
    }

    @Test
    fun `ReplayCommand passes Host rawEnv to WorkspaceGit and WorkspaceFingerprinter`() {
        val fixture = LoopFixture(root.resolve("replay-case").createDirectories())
        val ignoringHome = homeIgnoring("replay-ignoring-home", "ignored-by-host.txt")
        val plainHome = root.resolve("replay-plain-home").createDirectories()

        fixture.writeWorkflow(
            extra =
                """
                |kinds:
                |  code:
                |    verify:
                |      checks:
                |        - { type: command, run: "test -f hello.txt" }
                """.trimMargin(),
        )
        fixture.issue("t-1")
        val workspace = fixture.workspace("t-1").createDirectories()
        IsolatedGit.run(workspace, "init", "-q", "-b", "main")
        workspace.resolve("hello.txt").writeText("hello\n")
        IsolatedGit.run(workspace, "add", ".")
        IsolatedGit.run(workspace, "commit", "-q", "-m", "first")
        workspace.resolve("ignored-by-host.txt").writeText("scratch\n")

        val expectedFingerprint =
            WorkspaceFingerprinter(WorkspaceGit(IsolatedGit.env(ignoringHome, ignoreGlobalConfig = false)))
                .of(workspace)
                .getOrThrow()
        assertContains(expectedFingerprint, ":${WorkspaceFingerprint.EMPTY_HASH}:${WorkspaceFingerprint.EMPTY_HASH}")

        val attemptId = "4f0a0c1e-0000-4000-8000-000000000001"
        fixture.seed(
            fixture.attemptStarted(attemptId, "t-1"),
            fixture.attemptStarted(attemptId, "t-1").copy(
                kind = "verdict",
                data = mapOf("verdict" to "verified", "fingerprint" to expectedFingerprint, "checks" to "1"),
            ),
            fixture.attemptFinished(attemptId, "t-1"),
        )

        val matched = fixture.inProcess("replay", attemptId, "--verify", env = mapOf("HOME" to ignoringHome.toString()))
        assertEquals(0, matched.exitCode, matched.toString())

        val mismatched = fixture.inProcess("replay", attemptId, "--verify", env = mapOf("HOME" to plainHome.toString()))
        assertEquals(4, mismatched.exitCode, mismatched.toString())
        assertContains(mismatched.stderr, "the workspace changed since the verdict")
    }
}
