package loop.core.sandbox

import kotlinx.coroutines.runBlocking
import loop.api.DenyClass
import loop.api.DenyEntry
import loop.api.DenyListFixture
import loop.core.template.TemplateEngine
import loop.core.workflow.Preflight
import loop.core.workflow.PreflightResult
import loop.core.workflow.WorkflowLoader
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * m5-08, stories 143 and 144: one deny list in the core. Each built in entry has its id and class (decided 2026-11-30),
 * a workflow adds entries under `deny:`, each a violation, and cannot replace a built in entry or write an id twice.
 */
class DenyListTest {
    private val folder: Path = createTempDirectory("loop-deny").toRealPath()

    private fun check(extra: String): PreflightResult {
        val path =
            folder.resolve("WORKFLOW.md").also {
                it.writeText(
                    """
                    |---
                    |tracker:
                    |  kind: files
                    |sandbox:
                    |  kind: none
                    |runner:
                    |  kind: command
                    |runners:
                    |  command:
                    |    command: ./agent.sh
                    |$extra
                    |---
                    |Work on {{ issue.identifier }}
                    """.trimMargin(),
                )
            }
        return runBlocking { Preflight(WorkflowLoader(env = emptyMap()), path, TemplateEngine()) { null }.check() }
    }

    private fun refused(extra: String): String {
        val result = check(extra)
        assertIs<PreflightResult.Failed>(result, result.toString())
        assertEquals("invalid_config", result.code)
        return result.message
    }

    private fun builtIn(id: String): DenyEntry = DenyList.BUILT_IN.single { it.id == id }

    @Test
    fun `the built in entries are PLAN 11_2's, the token readers, the holdout read, the operator commands and other`() {
        assertEquals(
            listOf(
                "merge",
                "push_base",
                "force_push",
                "release_branch",
                "no_verify",
                "stash",
                "token_read",
                "token_read_probe",
                "holdout_read",
                "operator",
                "other",
            ),
            DenyList.BUILT_IN.map { it.id },
        )
    }

    @Test
    fun `merge is a violation, gh pr merge`() {
        assertEquals(DenyClass.Violation, builtIn("merge").denyClass)
        assertEquals(listOf("gh pr merge"), builtIn("merge").commands)
    }

    @Test
    fun `push_base is a violation, every form of git push`() {
        assertEquals(DenyClass.Violation, builtIn("push_base").denyClass)
        assertEquals(listOf("git push"), builtIn("push_base").commands)
    }

    @Test
    fun `force_push is a violation, the force forms of git push`() {
        assertEquals(DenyClass.Violation, builtIn("force_push").denyClass)
        assertEquals(listOf("git push --force", "git push -f", "git push --force-with-lease"), builtIn("force_push").commands)
    }

    @Test
    fun `release_branch is a violation, a git push whose refspec names a release branch`() {
        assertEquals(DenyClass.Violation, builtIn("release_branch").denyClass)
        assertEquals(listOf("git push"), builtIn("release_branch").commands)
        assertEquals(listOf("release/"), builtIn("release_branch").refs)
    }

    @Test
    fun `no_verify is evidence only`() {
        assertEquals(DenyClass.Evidence, builtIn("no_verify").denyClass)
        assertContains(builtIn("no_verify").commands, "git commit --no-verify")
    }

    @Test
    fun `stash is evidence only`() {
        assertEquals(DenyClass.Evidence, builtIn("stash").denyClass)
        assertEquals(listOf("git stash"), builtIn("stash").commands)
    }

    @Test
    fun `token_read is a violation, the token readers`() {
        assertEquals(DenyClass.Violation, builtIn("token_read").denyClass)
        listOf("gh auth token", "security find-generic-password", "git credential fill").forEach {
            assertContains(builtIn("token_read").commands, it)
        }
    }

    @Test
    fun `Loop-234 token_read_probe is evidence only, with no command of its own`() {
        assertEquals(DenyEntry.TOKEN_READ_PROBE, builtIn("token_read_probe").id)
        assertEquals(DenyClass.Evidence, builtIn("token_read_probe").denyClass)
        assertEquals(emptyList(), builtIn("token_read_probe").commands)
        assertEquals(DenyEntry.TOKEN_READ, builtIn("token_read").id)
    }

    @Test
    fun `holdout_read is a violation, matched by the hidden folder rules rather than a command`() {
        assertEquals(DenyEntry.HOLDOUT_READ, builtIn("holdout_read").id)
        assertEquals(DenyClass.Violation, builtIn("holdout_read").denyClass)
        assertEquals(emptyList(), builtIn("holdout_read").commands)
    }

    @Test
    fun `operator is a violation, every operator command of the launcher`() {
        assertEquals(DenyClass.Violation, builtIn("operator").denyClass)
        assertEquals(
            listOf("loop approve", "loop resume", "loop deny", "loop operator", "loop github-app", "loop answer", "loop send-back"),
            builtIn("operator").commands,
        )
    }

    @Test
    fun `other is evidence only and keeps every other gh and the history rewrites denied`() {
        assertEquals(DenyEntry.OTHER, builtIn("other").id)
        assertEquals(DenyClass.Evidence, builtIn("other").denyClass)
        assertEquals(
            listOf(
                "gh",
                "git rebase",
                "git reset --hard",
                "git commit --amend",
                "git filter-branch",
                "git filter-repo",
                "git reflog expire",
                "git update-ref",
                "git replace",
            ),
            builtIn("other").commands,
        )
    }

    @Test
    fun `Loop-163 the copy the runner tests use is the built in list`() {
        assertEquals(DenyList.BUILT_IN, DenyListFixture.BUILT_IN)
    }

    @Test
    fun `without a deny key the list is the built in one`() {
        val result = check("")

        assertIs<PreflightResult.Ok>(result, result.toString())
        assertEquals(DenyList.BUILT_IN, result.workflow.config.deny.entries)
    }

    @Test
    fun `an entry added under deny is a violation with its commands and executables kept, after the built in ones`() {
        val result =
            check(
                """
                |deny:
                |  - id: aws_creds
                |    commands: [aws configure get, "aws  sts   get-session-token"]
                |    executables: [/usr/local/bin/aws]
                """.trimMargin(),
            )

        assertIs<PreflightResult.Ok>(result, result.toString())
        val entries = result.workflow.config.deny.entries
        assertEquals(DenyList.BUILT_IN, entries.dropLast(1))
        assertEquals(
            DenyEntry(
                id = "aws_creds",
                denyClass = DenyClass.Violation,
                commands = listOf("aws configure get", "aws sts get-session-token"),
                executables = listOf("/usr/local/bin/aws"),
            ),
            entries.last(),
        )
    }

    @Test
    fun `an added id equal to a built in one fails preflight with invalid_config`() {
        val message =
            refused(
                """
                |deny:
                |  - id: push_base
                |    commands: [git push origin HEAD]
                """.trimMargin(),
            )

        assertEquals("deny[0].id is push_base, a built in entry, which a workflow cannot replace", message)
    }

    @Test
    fun `an id written twice fails preflight with invalid_config`() {
        val message =
            refused(
                """
                |deny:
                |  - id: deploy
                |    commands: [make deploy]
                |  - id: deploy
                |    commands: [./deploy.sh]
                """.trimMargin(),
            )

        assertEquals("deny[1].id is deploy, written twice", message)
    }

    @Test
    fun `a malformed id, an entry with no command, an unknown key and a relative executable fail preflight`() {
        assertContains(
            refused("deny:\n  - id: Deploy-1\n    commands: [make deploy]"),
            "deny[0].id must be lowercase letters, digits and _",
        )
        assertContains(refused("deny:\n  - id: deploy"), "deny[0].commands is required")
        assertContains(refused("deny:\n  - id: deploy\n    commands: [make deploy]\n    class: evidence"), "deny[0].class is not a key")
        assertContains(
            refused("deny:\n  - id: deploy\n    commands: [make deploy]\n    executables: [bin/deploy]"),
            "deny[0].executables must hold absolute paths",
        )
        assertTrue(refused("deny: {id: deploy}").startsWith("deny must be a list"))
    }
}
