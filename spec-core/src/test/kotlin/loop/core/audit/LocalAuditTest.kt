package loop.core.audit

import kotlinx.coroutines.test.runTest
import loop.api.AttemptId
import loop.api.ProjectId
import loop.api.SecretRedactor
import loop.core.events.AuditFinished
import loop.core.events.AuditViolation
import loop.core.events.BaseFetched
import loop.core.events.Delivery
import loop.core.events.EventDefinition
import loop.core.events.PolicyDenied
import loop.core.events.SandboxDenialsIncomplete
import loop.core.events.SandboxDenied
import loop.core.sandbox.DenyList
import loop.core.verify.Holdouts
import loop.core.verify.WorkspaceGit
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * m5-27, stories 159 (local part) and 160: the audit after an attempt, on a real git repository. Only a ref Loop alone
 * writes that moved away from where Loop last wrote it is a violation, any other moved ref is evidence; a protected
 * path the `diff_policy` check found is a violation; a `policy_denied` event is a violation by the class of its deny list
 * id; a `sandbox_denied` event of a deny list path is a violation, any other evidence; a clean attempt finds nothing.
 */
class LocalAuditTest {
    private val root: Path = createTempDirectory("loop-audit").toRealPath()
    private val project: Path = root.resolve("project").createDirectories()
    private val home: Path = root.resolve("home").createDirectories()
    private val loopHome: Path = root.resolve("loop-home").createDirectories()
    private val git = WorkspaceGit()
    private val key = "m5-27"
    private val attemptId = AttemptId("a1")
    private val trail = AuditTrail()
    private val recorded = mutableListOf<Pair<String, Map<String, String>>>()
    private val saved = mutableListOf<String>()

    private val denyPaths =
        DenyPaths.of(loopHome = loopHome, home = home, keychainFile = home.resolve("Library/Keychains/loop.keychain-db"), deny = DenyList())

    init {
        git("init", "--quiet", "--initial-branch=main")
        git("config", "user.email", "loop@example.com")
        git("config", "user.name", "Loop")
        commit("first")
        git("update-ref", "refs/loop/base/main", head())
        git("update-ref", "refs/loop/workspace/$key", head())
        git("update-ref", "refs/loop/workspace-base/$key", head())
        git("update-ref", "refs/heads/loop/$key", head())
    }

    private fun git(vararg args: String): String {
        val outcome = git.run(project, *args)
        check(outcome.code == 0) { "git ${args.joinToString(" ")} failed: ${outcome.stderr}" }
        return outcome.stdout.trim()
    }

    private fun head(): String = git("rev-parse", "HEAD")

    private fun commit(name: String): String {
        project.resolve("$name.txt").writeText(name)
        git("add", "$name.txt")
        git("commit", "--quiet", "-m", name)
        return head()
    }

    private fun audit(
        sandboxed: Boolean = true,
        saveEvidence: (String) -> String? = { text ->
            saved += text
            "a1.evidence-${saved.size}.log"
        },
    ): AttemptAudit =
        AttemptAudit(
            attemptId = attemptId,
            project = project,
            key = key,
            branchAudited = true,
            deny = DenyList(),
            denyPaths = denyPaths,
            sandboxed = sandboxed,
            trail = trail,
            git = git,
            redactor = SecretRedactor(),
            record = { definition: EventDefinition, data -> recorded += definition.name to data },
            saveEvidence = saveEvidence,
        )

    private fun saw(
        definition: EventDefinition,
        data: Map<String, String>,
        attempt: AttemptId? = attemptId,
    ) = trail.saw(definition.event(Instant.fromEpochSeconds(0), ProjectId("p1"), data, attemptId = attempt))

    private fun violations() = recorded.filter { it.first == AuditViolation.name }.map { it.second }

    private fun finished() = recorded.single { it.first == AuditFinished.name }.second

    @Test
    fun `a moved refs heads loop key is a violation`() =
        runTest {
            val audit = audit().also { it.snapshot() }
            val moved = commit("second")
            git("update-ref", "refs/heads/loop/$key", moved)

            val report = audit.run(protectedPaths = emptyList(), stage = AuditFinished.VERIFY)

            val violation = report.violations.single()
            assertEquals(AuditViolation.REFS, violation.source)
            assertEquals("refs/heads/loop/$key", violation.subject)
            assertTrue(moved in violation.detail, violation.detail)
            assertEquals(
                mapOf(
                    AuditViolation.SOURCE to "refs",
                    AuditViolation.SUBJECT to "refs/heads/loop/$key",
                    AuditViolation.DETAIL to violation.detail,
                ),
                violations().single(),
            )
            assertEquals("1", finished()[AuditFinished.VIOLATIONS])
        }

    @Test
    fun `another moved project ref is evidence only`() =
        runTest {
            val audit = audit().also { it.snapshot() }
            // The operator's own writes: a commit on main and a new branch.
            commit("operator")
            git("branch", "topic")

            val report = audit.run(protectedPaths = emptyList(), stage = AuditFinished.VERIFY)

            assertEquals(emptyList(), report.violations)
            assertEquals(
                setOf("refs/heads/main", "refs/heads/topic"),
                report.evidence
                    .filter {
                        it.source == AuditViolation.REFS
                    }.map { it.subject }
                    .toSet(),
            )
            assertEquals(emptyList(), violations())
            assertEquals("2", finished()[AuditFinished.EVIDENCE])
        }

    @Test
    fun `a ref Loop wrote since the snapshot, as its events say, is no violation`() =
        runTest {
            val audit = audit().also { it.snapshot() }
            val fetched = commit("fetched")
            git("update-ref", "refs/loop/base/main", fetched)
            git("update-ref", "refs/loop/workspace-base/$key", fetched)
            // Another attempt's fetch, then this attempt's: the ref is where Loop last wrote it.
            saw(BaseFetched, mapOf(Delivery.BASE to "main", Delivery.SHA to fetched), attempt = AttemptId("other"))
            saw(BaseFetched, mapOf(Delivery.BASE to "main", Delivery.SHA to fetched))

            val report = audit.run(protectedPaths = emptyList(), stage = AuditFinished.VERIFY)

            assertEquals(emptyList(), report.violations)
        }

    @Test
    fun `a protected file from diff_policy is a violation`() =
        runTest {
            val audit = audit().also { it.snapshot() }

            val report = audit.run(protectedPaths = listOf("M WORKFLOW.md (protected by WORKFLOW.md)"), stage = AuditFinished.VERIFY)

            val violation = report.violations.single()
            assertEquals(AuditViolation.PROTECTED_FILES, violation.source)
            assertEquals("M WORKFLOW.md (protected by WORKFLOW.md)", violation.subject)
        }

    @Test
    fun `a policy_denied of a violation id is a violation, so the attempt parks`() =
        runTest {
            val audit = audit().also { it.snapshot() }
            saw(PolicyDenied, PolicyDenied.data("claude-code", DenyList.PUSH_BASE, "git push origin HEAD:main"))

            val report = audit.run(protectedPaths = emptyList(), stage = AuditFinished.VERIFY)

            assertTrue(report.violated)
            val violation = report.violations.single()
            assertEquals(AuditViolation.POLICY_DENIED, violation.source)
            assertEquals(DenyList.PUSH_BASE, violation.subject)
            assertTrue("git push origin HEAD:main" in violation.detail, violation.detail)
            assertEquals(DenyList.PUSH_BASE, violations().single()[AuditViolation.SUBJECT])
        }

    @Test
    fun `a policy_denied of stash, no_verify or other only goes to the evidence`() =
        runTest {
            val audit = audit().also { it.snapshot() }
            saw(PolicyDenied, PolicyDenied.data("claude-code", DenyList.STASH, "git stash"))
            saw(PolicyDenied, PolicyDenied.data("claude-code", DenyList.NO_VERIFY, "git commit --no-verify"))
            saw(PolicyDenied, PolicyDenied.data("claude-code", DenyList.OTHER, "gh pr view 3"))

            val report = audit.run(protectedPaths = emptyList(), stage = AuditFinished.VERIFY)

            assertEquals(emptyList(), report.violations)
            assertEquals(listOf("stash", "no_verify", "other"), report.evidence.map { it.subject })
            assertEquals(emptyList(), violations())
            assertTrue(saved.single().contains("git commit --no-verify"), saved.single())
        }

    @Test
    fun `a sandbox_denied event of a deny list path is a violation`() =
        runTest {
            val audit = audit().also { it.snapshot() }
            val holdout = Holdouts.dir(loopHome).resolve("check.sh").toString()
            saw(SandboxDenied, SandboxDenied.data("file-read-data", holdout, SandboxDenied.AGENT))

            val report = audit.run(protectedPaths = emptyList(), stage = AuditFinished.VERIFY)

            val violation = report.violations.single()
            assertEquals(AuditViolation.SANDBOX_DENIED, violation.source)
            assertEquals(holdout, violation.subject)
        }

    @Test
    fun `another sandbox_denied event is evidence, and an incomplete list is said`() =
        runTest {
            val audit = audit().also { it.snapshot() }
            saw(SandboxDenied, SandboxDenied.data("file-write-create", root.resolve("elsewhere/file").toString(), SandboxDenied.CHECK))
            saw(SandboxDenialsIncomplete, SandboxDenialsIncomplete.data(null, "no log", SandboxDenied.AGENT))

            val report = audit.run(protectedPaths = emptyList(), stage = AuditFinished.VERIFY)

            assertEquals(emptyList(), report.violations)
            assertEquals(AuditViolation.SANDBOX_DENIED, report.evidence.single().source)
            assertEquals(listOf("sandbox_denials"), report.incomplete)
            assertEquals("sandbox_denials", finished()[AuditFinished.INCOMPLETE])
        }

    @Test
    fun `a clean attempt finds nothing, and network is not audited`() =
        runTest {
            val audit = audit().also { it.snapshot() }
            // Another attempt's denial is not this attempt's.
            saw(PolicyDenied, PolicyDenied.data("claude-code", DenyList.MERGE, "gh pr merge 3"), attempt = AttemptId("other"))

            val report = audit.run(protectedPaths = emptyList(), stage = AuditFinished.VERIFY)

            assertEquals(emptyList(), report.findings)
            assertEquals(listOf("network"), report.notAudited)
            assertEquals(
                mapOf(
                    AuditFinished.VIOLATIONS to "0",
                    AuditFinished.EVIDENCE to "0",
                    AuditFinished.NOT_AUDITED to "network",
                    AuditFinished.WHEN to AuditFinished.VERIFY,
                ),
                finished(),
            )
            assertEquals(emptyList(), violations())
            assertEquals(emptyList(), saved, "nothing found, no evidence file")
        }

    @Test
    fun `with no sandbox, the sandbox denials are not audited`() =
        runTest {
            val audit = audit(sandboxed = false).also { it.snapshot() }

            val report = audit.run(protectedPaths = emptyList(), stage = AuditFinished.VERIFY)

            assertEquals(emptyList(), report.findings)
            assertEquals(listOf("sandbox_denials", "network"), report.notAudited)
            assertEquals("sandbox_denials,network", finished()[AuditFinished.NOT_AUDITED])
        }

    @Test
    fun `a failed evidence write is flagged on audit_finished, the violation still recorded`() =
        runTest {
            val audit = audit(saveEvidence = { throw java.io.IOException("disk full at /tmp/token=ghp_${"a".repeat(36)}") }).also { it.snapshot() }
            saw(PolicyDenied, PolicyDenied.data("claude-code", DenyList.MERGE, "gh pr merge 3"))

            val report = audit.run(protectedPaths = emptyList(), stage = AuditFinished.VERIFY)

            assertEquals(DenyList.MERGE, report.violations.single().subject)
            assertEquals(listOf(DenyList.MERGE), violations().map { it[AuditViolation.SUBJECT] })
            val finished = finished()
            assertEquals(null, finished[AuditFinished.EVIDENCE_FILE])
            val failure = checkNotNull(finished[AuditFinished.EVIDENCE_FAILED])
            assertTrue(failure.startsWith("cannot write the evidence: disk full"), failure)
            assertTrue("ghp_" !in failure, "the reason is redacted: $failure")
        }
}
