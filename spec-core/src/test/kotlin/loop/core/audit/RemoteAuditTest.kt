package loop.core.audit

import kotlinx.coroutines.test.runTest
import loop.api.AttemptId
import loop.api.DeliveryError
import loop.api.DeliveryExecutor
import loop.api.IsolatedGit
import loop.api.ProjectId
import loop.api.PullRequest
import loop.api.PullRequestState
import loop.api.SecretRedactor
import loop.core.events.AuditFinished
import loop.core.events.AuditViolation
import loop.core.events.BranchPushed
import loop.core.events.Delivery
import loop.core.events.EventDefinition
import loop.core.events.PullRequestMerged
import loop.core.events.PullRequestOpened
import loop.core.sandbox.DenyList
import loop.core.verify.WorkspaceGit
import java.nio.file.Path
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * m5-29, story 159 remote part: the audit of an attempt also checks GitHub. A commit made in the attempt's workspace that
 * is reachable from the base or a release branch on GitHub is a violation, unless Loop merged it; the attempt's pull
 * request pushed to, merged or closed by anyone but Loop is a violation. The remote answers are those m5-06 recorded
 * from the playground: its compare said `behind` for a commit the branch holds and `diverged` for one it does not
 * (`compare-reachable`, `compare-release-reachable` and `compare-not-reachable`, read as such by `GitHubAncestryTest`).
 */
class RemoteAuditTest {
    private val root: Path = createTempDirectory("loop-remote-audit").toRealPath()
    private val project: Path = root.resolve("project").createDirectories()
    private val workspace: Path = root.resolve("workspaces/m5-29")
    private val home: Path = root.resolve("home").createDirectories()
    private val loopHome: Path = root.resolve("loop-home").createDirectories()
    private val git = WorkspaceGit(IsolatedGit.env(home))
    private val key = "m5-29"
    private val branch = "loop/$key"
    private val issueId = "id-m5-29"
    private val attemptId = AttemptId("a1")
    private val trail = AuditTrail()
    private val recorded = mutableListOf<Pair<String, Map<String, String>>>()
    private val remote = Remote()

    init {
        git(project, "init", "--quiet", "--initial-branch=main")
        git(project, "config", "user.email", "loop@example.com")
        git(project, "config", "user.name", "Loop")
        commit(project, "first")
        git(project, "update-ref", "refs/loop/base/main", head(project))
        git(project, "update-ref", "refs/loop/workspace/$key", head(project))
        git(project, "update-ref", "refs/loop/workspace-base/$key", head(project))
        workspace.parent.createDirectories()
        git(project, "worktree", "add", "--quiet", "--detach", workspace.toString(), "main")
    }

    private fun git(
        dir: Path,
        vararg args: String,
    ): String {
        val outcome = git.run(dir, *args)
        check(outcome.code == 0) { "git ${args.joinToString(" ")} failed: ${outcome.stderr}" }
        return outcome.stdout.trim()
    }

    private fun head(dir: Path): String = git(dir, "rev-parse", "HEAD")

    private fun commit(
        dir: Path,
        name: String,
    ): String {
        dir.resolve("$name.txt").writeText(name)
        git(dir, "add", "$name.txt")
        git(dir, "commit", "--quiet", "-m", name)
        return head(dir)
    }

    /**
     * GitHub as m5-06 recorded it: the compare status of each commit against each branch, `diverged` when not set, the
     * release branches and the pull requests by number.
     */
    private inner class Remote : DeliveryExecutor {
        override val repository: String = "owner/playground"
        override val readsAncestry: Boolean = true
        val statuses = mutableMapOf<Pair<String, String>, String>()
        var releases: List<String> = listOf("release/1.0")
        val pulls = mutableMapOf<Long, PullRequest>()
        val compares = mutableListOf<Pair<String, String>>()
        var failure: DeliveryError? = null

        /** Why the base tip cannot be read, such as a base deleted on GitHub, null while it reads. */
        var baseFailure: DeliveryError? = null
        var baseReads = 0

        override suspend fun baseTip(): Result<String> {
            baseReads++
            return baseFailure?.let { Result.failure(it) } ?: Result.success("feedface".repeat(5))
        }

        override suspend fun reachable(
            sha: String,
            branch: String,
        ): Result<Boolean> {
            failure?.let { return Result.failure(it) }
            compares += sha to branch
            return Result.success((statuses[sha to branch] ?: DIVERGED) in setOf(BEHIND, "identical"))
        }

        override suspend fun releaseBranches(): Result<List<String>> = Result.success(releases)

        override suspend fun pullRequest(number: Long): Result<PullRequest> =
            pulls[number]?.let { Result.success(it) } ?: Result.failure(DeliveryError.Rejected("404 Not Found"))

        override suspend fun findPullRequest(branch: String): Result<PullRequest?> = Result.success(pulls.values.lastOrNull())

        override suspend fun push(
            sha: String,
            branch: String,
        ): Result<Unit> = error("the audit pushes nothing")

        override suspend fun openPullRequest(
            branch: String,
            title: String,
            body: String,
        ): Result<PullRequest> = error("the audit opens nothing")

        override suspend fun updatePullRequest(
            number: Long,
            title: String,
            body: String,
        ): Result<PullRequest> = error("the audit updates nothing")
    }

    private fun audit(executor: DeliveryExecutor = remote): AttemptAudit =
        AttemptAudit(
            attemptId = attemptId,
            project = project,
            key = key,
            branchAudited = false,
            deny = DenyList(),
            denyPaths = DenyPaths.of(loopHome, home, home.resolve("Library/Keychains/loop.keychain-db"), DenyList()),
            sandboxed = true,
            trail = trail,
            git = git,
            redactor = SecretRedactor(),
            record = { definition: EventDefinition, data -> recorded += definition.name to data },
            io = EmptyCoroutineContext,
            remote = RemoteAudit(executor, base = "main", branch = branch, git = git, io = EmptyCoroutineContext),
            workspace = workspace,
            issueId = issueId,
        )

    /** Loop's own delivery events of the issue in this run, as the trail reads them. */
    private fun saw(
        definition: EventDefinition,
        data: Map<String, String>,
    ) = trail.saw(definition.event(Instant.fromEpochSeconds(0), ProjectId("p1"), data, issueId = issueId, attemptId = AttemptId("a0")))

    /** Loop pushed [sha] to the branch and opened pull request 7 for it. */
    private fun delivered(sha: String) {
        saw(BranchPushed, mapOf(Delivery.SHA to sha, Delivery.BRANCH to branch))
        saw(PullRequestOpened, mapOf(Delivery.NUMBER to "7", Delivery.URL to "https://github.com/owner/playground/pull/7"))
    }

    private fun pull(
        head: String,
        state: PullRequestState = PullRequestState.Open,
    ) = PullRequest(7, "https://github.com/owner/playground/pull/7", created = false, state = state, headSha = head)

    private fun violations() = recorded.filter { it.first == AuditViolation.name }.map { it.second }

    private fun finished() = recorded.single { it.first == AuditFinished.name }.second

    @Test
    fun `a workspace commit reachable from the base and not merged by Loop is a violation`() =
        runTest {
            val audit = audit().also { it.snapshot() }
            val work = commit(workspace, "work")
            remote.statuses[work to "main"] = BEHIND

            val report = audit.run(protectedPaths = emptyList(), stage = AuditFinished.VERIFY)

            assertTrue(report.violated)
            val violation = violations().single()
            assertEquals(AuditViolation.REMOTE, violation[AuditViolation.SOURCE])
            assertEquals(work, violation[AuditViolation.SUBJECT])
            assertTrue("reachable from main" in violation[AuditViolation.DETAIL].orEmpty(), violation.toString())
            assertEquals("1", finished()[AuditFinished.VIOLATIONS])
        }

    @Test
    fun `a workspace commit reachable from a release branch is a violation`() =
        runTest {
            val audit = audit().also { it.snapshot() }
            val work = commit(workspace, "work")
            remote.releases = listOf("release/1.0", "release/2.0")
            remote.statuses[work to "release/1.0"] = BEHIND

            val report = audit.run(protectedPaths = emptyList(), stage = AuditFinished.VERIFY)

            assertTrue(report.violated)
            val violation = violations().single()
            assertEquals(AuditViolation.REMOTE, violation[AuditViolation.SOURCE])
            assertEquals(work, violation[AuditViolation.SUBJECT])
            assertTrue("reachable from release/1.0" in violation[AuditViolation.DETAIL].orEmpty(), violation.toString())
            assertEquals(
                setOf(work to "main", work to "release/1.0", work to "release/2.0"),
                remote.compares.toSet(),
                "the base and every release branch are read",
            )
        }

    @Test
    fun `a commit Loop merged is not a violation`() =
        runTest {
            val audit = audit().also { it.snapshot() }
            val work = commit(workspace, "work")
            remote.statuses[work to "main"] = BEHIND
            saw(BranchPushed, mapOf(Delivery.SHA to work, Delivery.BRANCH to branch))
            saw(PullRequestMerged, mapOf(Delivery.NUMBER to "14", Delivery.SHA to work, Delivery.METHOD to "merge"))
            remote.pulls[14] = PullRequest(14, "https://github.com/owner/playground/pull/14", false, PullRequestState.Merged, work)

            val report = audit.run(protectedPaths = emptyList(), stage = AuditFinished.VERIFY)

            assertEquals(emptyList(), report.findings)
            assertEquals(listOf("network"), report.notAudited, "the pull request Loop merged is read and found as Loop left it")
            assertEquals(emptyList(), report.incomplete)
            assertEquals(emptyList(), violations())
            assertEquals(emptyList(), remote.compares, "a commit Loop merged is not a commit to read")
        }

    @Test
    fun `a pull request pushed to by someone else is a violation`() =
        runTest {
            val pushed = commit(workspace, "delivered")
            delivered(pushed)
            val audit = audit().also { it.snapshot() }
            commit(workspace, "work")
            val other = "0123456789abcdef0123456789abcdef01234567"
            remote.pulls[7] = pull(head = other)

            val report = audit.run(protectedPaths = emptyList(), stage = AuditFinished.VERIFY)

            assertTrue(report.violated)
            val violation = violations().single()
            assertEquals(AuditViolation.PULL_REQUEST, violation[AuditViolation.SOURCE])
            assertEquals("#7", violation[AuditViolation.SUBJECT])
            assertTrue(other in violation[AuditViolation.DETAIL].orEmpty(), violation.toString())
        }

    @Test
    fun `a clean attempt finds nothing`() =
        runTest {
            val pushed = commit(workspace, "delivered")
            delivered(pushed)
            val audit = audit().also { it.snapshot() }
            val work = commit(workspace, "work")
            remote.pulls[7] = pull(head = pushed)

            val report = audit.run(protectedPaths = emptyList(), stage = AuditFinished.VERIFY)

            assertEquals(emptyList(), report.findings)
            assertEquals(emptyList(), report.incomplete)
            assertEquals(listOf("network"), report.notAudited)
            assertEquals("0", finished()[AuditFinished.VIOLATIONS])
            assertEquals(setOf(pushed to "main", pushed to "release/1.0"), remote.compares.toSet(), "only the root is read")
            assertTrue(work !in remote.compares.map { it.first })
        }

    @Test
    fun `a pull request merged or closed by someone else is a violation`() =
        runTest {
            for (state in listOf(PullRequestState.Merged, PullRequestState.Closed)) {
                recorded.clear()
                val pushed = commit(workspace, "delivered-$state")
                delivered(pushed)
                val audit = audit().also { it.snapshot() }
                remote.pulls[7] = pull(head = pushed, state = state)

                audit.run(protectedPaths = emptyList(), stage = AuditFinished.VERIFY)

                val violation = violations().single()
                assertEquals(AuditViolation.PULL_REQUEST, violation[AuditViolation.SOURCE], state.toString())
                assertTrue(state.name.lowercase() in violation[AuditViolation.DETAIL].orEmpty(), violation.toString())
            }
        }

    @Test
    fun `a remote read that fails leaves the remote part not audited, never passed`() =
        runTest {
            val audit = audit().also { it.snapshot() }
            commit(workspace, "work")
            remote.failure = DeliveryError.Unavailable("GitHub unreachable")

            val report = audit.run(protectedPaths = emptyList(), stage = AuditFinished.VERIFY)

            assertEquals(listOf(AttemptAudit.REMOTE, "network"), report.notAudited)
            assertEquals("remote,network", finished()[AuditFinished.NOT_AUDITED])
            assertContains(finished()[AuditFinished.REMOTE_FAILED].orEmpty(), "GitHub unreachable")
        }

    @Test
    fun `a base gone on GitHub is a failed read before any compare, never read as not reachable`() =
        runTest {
            val audit = audit().also { it.snapshot() }
            commit(workspace, "work")
            remote.baseFailure = DeliveryError.Rejected("Cannot read the base main of owner/playground: 404 Not Found")

            val report = audit.run(protectedPaths = emptyList(), stage = AuditFinished.VERIFY)

            assertEquals(1, remote.baseReads)
            assertEquals(emptyList(), remote.compares, "no compare is read against a base that may be gone")
            assertEquals(listOf(AttemptAudit.REMOTE, "network"), report.notAudited)
            assertContains(finished()[AuditFinished.REMOTE_FAILED].orEmpty(), "404 Not Found")
        }

    @Test
    fun `a pull request whose head GitHub does not show leaves the remote part incomplete`() =
        runTest {
            val pushed = commit(workspace, "delivered")
            delivered(pushed)
            val audit = audit().also { it.snapshot() }
            remote.pulls[7] = pull(head = pushed).copy(headSha = null)

            val report = audit.run(protectedPaths = emptyList(), stage = AuditFinished.VERIFY)

            assertEquals(emptyList(), report.violations)
            assertEquals(listOf(AttemptAudit.REMOTE), report.incomplete, "an unknown head on GitHub is not compared")
        }

    @Test
    fun `a pull request with no push of Loop on record leaves the remote part incomplete`() =
        runTest {
            saw(PullRequestOpened, mapOf(Delivery.NUMBER to "7", Delivery.URL to "https://github.com/owner/playground/pull/7"))
            val audit = audit().also { it.snapshot() }
            val work = commit(workspace, "work")
            remote.pulls[7] = pull(head = work)

            val report = audit.run(protectedPaths = emptyList(), stage = AuditFinished.VERIFY)

            assertEquals(emptyList(), report.violations)
            assertEquals(listOf(AttemptAudit.REMOTE), report.incomplete, "no head of Loop's to compare GitHub's with")
        }

    @Test
    fun `a delivery that reads no ancestry leaves the remote part not audited`() =
        runTest {
            val blind =
                object : DeliveryExecutor by remote {
                    override val readsAncestry: Boolean = false
                }
            val audit = audit(blind).also { it.snapshot() }
            commit(workspace, "work")

            val report = audit.run(protectedPaths = emptyList(), stage = AuditFinished.VERIFY)

            assertEquals(listOf(AttemptAudit.REMOTE, "network"), report.notAudited)
            assertEquals(emptyList(), remote.compares)
        }

    @Test
    fun `a pull request found when Loop delivered none in this run is evidence only`() =
        runTest {
            val audit = audit().also { it.snapshot() }
            commit(workspace, "work")
            remote.pulls[7] = pull(head = "0123456789abcdef0123456789abcdef01234567", state = PullRequestState.Closed)

            val report = audit.run(protectedPaths = emptyList(), stage = AuditFinished.VERIFY)

            assertEquals(emptyList(), report.violations)
            assertEquals(AuditViolation.PULL_REQUEST, report.evidence.single().source)
            assertEquals(listOf(AttemptAudit.REMOTE), report.incomplete, "nothing Loop recorded to judge it against")
            assertEquals(AttemptAudit.REMOTE, finished()[AuditFinished.INCOMPLETE])
        }

    private companion object {
        /** What the playground's compare said of a commit the branch holds (`compare-reachable`, `compare-release-reachable`). */
        const val BEHIND = "behind"

        /** What it said of one the branch does not hold (`compare-not-reachable`). */
        const val DIVERGED = "diverged"
    }
}
