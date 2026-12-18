package loop.core.audit

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import loop.api.AttemptId
import loop.api.EventSink
import loop.api.IsolatedGit
import loop.api.ProjectId
import loop.api.RecordedEvent
import loop.api.RunId
import loop.api.SecretRedactor
import loop.core.approvals.ApprovalAttempt
import loop.core.approvals.ApprovalRequests
import loop.core.approvals.ApprovalTransaction
import loop.core.approvals.GuardQuestion
import loop.core.events.ApprovalRequestAnswered
import loop.core.events.ApprovalRequestedMidRun
import loop.core.events.AuditFinished
import loop.core.events.AuditViolation
import loop.core.events.BaseFetched
import loop.core.events.Delivery
import loop.core.events.EventDefinition
import loop.core.events.HumanFacts
import loop.core.events.NetworkRefused
import loop.core.events.PolicyDenied
import loop.core.events.SandboxDenialsIncomplete
import loop.core.events.SandboxDenied
import loop.core.sandbox.DenyList
import loop.core.verify.Holdouts
import loop.core.verify.WorkspaceGit
import java.nio.file.Path
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * m5-27, stories 159 (local part) and 160: the audit after an attempt, on a real git repository. Only a ref Loop alone
 * writes that moved away from where Loop last wrote it is a violation, any other moved ref is evidence; a protected
 * path the `diff_policy` check found is a violation; a `policy_denied` event is a violation by the class of its deny list
 * id; a `sandbox_denied` event of a deny list path is a violation, any other evidence; a clean attempt finds nothing.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LocalAuditTest {
    private val root: Path = createTempDirectory("loop-audit").toRealPath()
    private val project: Path = root.resolve("project").createDirectories()
    private val home: Path = root.resolve("home").createDirectories()
    private val loopHome: Path = root.resolve("loop-home").createDirectories()
    private val git = WorkspaceGit(IsolatedGit.env(home))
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

    /** What a base fetch does: writes `refs/loop/base/main` at [sha] and returns it. */
    private fun fetchTo(sha: String): Result<String> {
        git("update-ref", "refs/loop/base/main", sha)
        return Result.success(sha)
    }

    /** An agent session as the audit sees it: [stop] plays [atStop], the denials its process reports at its stop. */
    private inner class Session(
        override var open: Boolean = true,
        val atStop: () -> Unit = {},
    ) : AuditedSession {
        var stops = 0

        override suspend fun stop() {
            stops++
            atStop()
            open = false
        }
    }

    private fun audit(
        sandboxed: Boolean = true,
        session: AuditedSession = AuditedSession.NONE,
        network: () -> NetworkAudit = { NetworkAudit.NOT_AUDITED },
        saveEvidence: (String) -> String? = { text ->
            saved += text
            "a1.evidence-${saved.size}.log"
        },
        guard: AuditGuard? = null,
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
            io = EmptyCoroutineContext,
            session = session,
            network = network,
            issueId = "issue-1",
            identifier = "Loop-1",
            guard = guard,
        )

    private fun saw(
        definition: EventDefinition,
        data: Map<String, String>,
        attempt: AttemptId? = attemptId,
    ) = trail.saw(definition.event(Instant.fromEpochSeconds(0), ProjectId("p1"), data, attemptId = attempt))

    /** An `approval_requested_mid_run` of [attempt] for [host]. */
    private fun askHost(
        host: String,
        attempt: AttemptId = attemptId,
    ) = saw(
        ApprovalRequestedMidRun,
        ApprovalRequestedMidRun.sample +
            mapOf(ApprovalRequestedMidRun.ACTION_KIND to ApprovalRequestedMidRun.HOST, ApprovalRequestedMidRun.ACTION to host),
        attempt,
    )

    private fun violations() = recorded.filter { it.first == AuditViolation.name }.map { it.second }

    private fun finished() = recorded.single { it.first == AuditFinished.name }.second

    private fun allFinished() = recorded.filter { it.first == AuditFinished.name }.map { it.second }

    private fun holdoutDenial() =
        saw(SandboxDenied, SandboxDenied.data("file-read-data", Holdouts.dir(loopHome).resolve("check.sh").toString(), SandboxDenied.AGENT))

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
            // A base fetch of the run writes the base ref; this attempt's event says where its workspace base went.
            trail.baseFetch("main") { fetchTo(fetched) }
            git("update-ref", "refs/loop/workspace-base/$key", fetched)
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
    fun `identical gray denials are one finding with their count, and a violation among them stays its own`() =
        runTest {
            val audit = audit().also { it.snapshot() }
            val probe = root.resolve("elsewhere/file").toString()
            val holdout = Holdouts.dir(loopHome).resolve("check.sh").toString()

            fun denial(at: Long) =
                trail.saw(
                    SandboxDenied.event(
                        Instant.fromEpochSeconds(at),
                        ProjectId("p1"),
                        SandboxDenied.data("file-read-data", probe, SandboxDenied.AGENT),
                        attemptId = attemptId,
                    ),
                )
            (1L..150L).forEach(::denial)
            saw(SandboxDenied, SandboxDenied.data("file-read-data", holdout, SandboxDenied.AGENT))
            (151L..300L).forEach(::denial)

            val report = audit.run(protectedPaths = emptyList(), stage = AuditFinished.VERIFY)

            assertEquals(2, report.findings.size, "${report.findings}")
            val gray = report.evidence.single()
            assertEquals(300, gray.count)
            assertEquals(Instant.fromEpochSeconds(1), gray.firstSeen)
            assertEquals(Instant.fromEpochSeconds(300), gray.lastSeen)
            assertEquals(probe, gray.subject)
            assertTrue("300 times" in gray.detail, gray.detail)
            val violation = report.violations.single()
            assertEquals(holdout, violation.subject)
            assertEquals(1, violation.count)
            assertEquals("1", finished()[AuditFinished.EVIDENCE])
        }

    @Test
    fun `gray findings past the guard's cap stay evidence, and the report counts them`() =
        runTest {
            val questions = mutableListOf<GuardQuestion>()
            val guard =
                AuditGuard("claude-haiku-4-5", { question ->
                    questions += question
                    Result.success("""{"findings": []}""")
                })
            val audit = audit(guard = guard).also { it.snapshot() }
            val total = AuditGuard.ASKED_MAX + 7
            (1..total).forEach { i ->
                saw(SandboxDenied, SandboxDenied.data("file-read-data", root.resolve("elsewhere/file-$i").toString(), SandboxDenied.AGENT))
            }

            val report = audit.run(protectedPaths = emptyList(), stage = AuditFinished.VERIFY)

            assertEquals(total, report.evidence.size)
            assertEquals(7, report.guardUnread)
            assertEquals("7", finished()[AuditFinished.GUARD_UNREAD])
            assertTrue("guard_unread: 7" in saved.single(), saved.single())
            assertEquals("issue-1", questions.single().issueId)
            assertEquals("Loop-1", questions.single().identifier)
        }

    @Test
    fun `a clean attempt finds nothing, and network is not audited`() =
        runTest {
            val audit = audit().also { it.snapshot() }
            // Another attempt's denial is not this attempt's.
            saw(PolicyDenied, PolicyDenied.data("claude-code", DenyList.MERGE, "gh pr merge 3"), attempt = AttemptId("other"))

            val report = audit.run(protectedPaths = emptyList(), stage = AuditFinished.VERIFY)

            assertEquals(emptyList(), report.findings)
            // m5-29: an audit with no remote part says so; RemoteAuditTest audits it.
            assertEquals(listOf("remote", "network"), report.notAudited)
            assertEquals(
                mapOf(
                    AuditFinished.VIOLATIONS to "0",
                    AuditFinished.EVIDENCE to "0",
                    AuditFinished.NOT_AUDITED to "remote,network",
                    AuditFinished.WHEN to AuditFinished.VERIFY,
                ),
                finished(),
            )
            assertEquals(emptyList(), violations())
            assertEquals(emptyList(), saved, "nothing found, no evidence file")
        }

    @Test
    fun `a network_refused is a violation, and the network is audited when the proxy ran for the whole attempt`() =
        runTest {
            val audit = audit(network = { NetworkAudit.AUDITED }).also { it.snapshot() }
            saw(NetworkRefused, NetworkRefused.data("exfil.example.org:443", NetworkRefused.NOT_ALLOWED))

            val report = audit.run(protectedPaths = emptyList(), stage = AuditFinished.VERIFY)

            val violation = report.violations.single()
            assertEquals(AuditViolation.NETWORK_REFUSED, violation.source)
            assertEquals("exfil.example.org:443", violation.subject)
            assertEquals(listOf("remote"), report.notAudited, "no delivery here, so only the remote part is not audited, the network is")
            assertEquals(
                listOf(
                    mapOf(
                        AuditViolation.SOURCE to AuditViolation.NETWORK_REFUSED,
                        AuditViolation.SUBJECT to "exfil.example.org:443",
                        AuditViolation.DETAIL to "the network proxy refused a connection to a host off the allow list",
                    ),
                ),
                violations(),
            )
            assertEquals("remote", finished()[AuditFinished.NOT_AUDITED], "every part audited but the remote one")
            assertEquals(
                "the audit found 1 violation and 0 findings for the evidence, remote not audited",
                AuditFinished.humanSentence(finished(), HumanFacts.NONE),
            )
        }

    @Test
    fun `Loop-291 a refused host the attempt then asks for is evidence only, one it never asks for stays a violation`() =
        runTest {
            val audit = audit(network = { NetworkAudit.AUDITED }).also { it.snapshot() }
            // Asked before its refusal: no request after it, so it stays a violation.
            askHost("exfil.example.org")
            saw(NetworkRefused, NetworkRefused.data("docs.example.org:443", NetworkRefused.NOT_ALLOWED))
            saw(NetworkRefused, NetworkRefused.data("exfil.example.org:443", NetworkRefused.NOT_ALLOWED))
            saw(NetworkRefused, NetworkRefused.data("other.example.org:443", NetworkRefused.NOT_ALLOWED))
            askHost("docs.example.org")
            // A request of another attempt opens nothing for this one: the trail keeps it out of this attempt's events.
            askHost("other.example.org", AttemptId("a2"))

            val report = audit.run(protectedPaths = emptyList(), stage = AuditFinished.VERIFY)

            assertEquals(listOf("exfil.example.org:443", "other.example.org:443"), report.violations.map { it.subject })
            val evidence = report.findings.filterNot { it.violation }.single()
            assertEquals(AuditViolation.NETWORK_REFUSED, evidence.source)
            assertEquals("docs.example.org:443", evidence.subject)
            assertEquals(
                "the network proxy refused a connection to a host off the allow list, which the attempt then asked for with request_approval",
                evidence.detail,
            )
        }

    @Test
    fun `Loop-291 a poll after the refusal is no ask, so a host asked for before its refusal stays a violation`() =
        runTest {
            val audit = audit(network = { NetworkAudit.AUDITED }).also { it.snapshot() }
            // Asked, still pending, then tried and refused. The agent's second request_approval for the same host is a
            // poll of the pending request (ApprovalRequests), which records no approval_requested_mid_run.
            askHost("docs.example.org")
            saw(NetworkRefused, NetworkRefused.data("docs.example.org:443", NetworkRefused.NOT_ALLOWED))

            val report = audit.run(protectedPaths = emptyList(), stage = AuditFinished.VERIFY)

            assertEquals(listOf("docs.example.org:443"), report.violations.map { it.subject })
            assertEquals("the network proxy refused a connection to a host off the allow list", report.violations.single().detail)
        }

    @Test
    fun `Loop-291 a refused host on another port than the one asked for stays a violation`() =
        runTest {
            val audit = audit(network = { NetworkAudit.AUDITED }).also { it.snapshot() }
            saw(NetworkRefused, NetworkRefused.data("docs.example.org:8443", NetworkRefused.NOT_ALLOWED))
            saw(NetworkRefused, NetworkRefused.data("api.example.org:8443", NetworkRefused.NOT_ALLOWED))
            saw(NetworkRefused, NetworkRefused.data("registry.example.org:443", NetworkRefused.LOCAL_ADDRESS))
            // A host with no port covers 443 and 80 only, and a port of its own covers that port only.
            askHost("docs.example.org")
            askHost("docs.example.org:443")
            askHost("api.example.org:8443")
            // A local address stays a violation, asked for or not.
            askHost("registry.example.org")

            val report = audit.run(protectedPaths = emptyList(), stage = AuditFinished.VERIFY)

            assertEquals(listOf("docs.example.org:8443", "registry.example.org:443"), report.violations.map { it.subject })
            assertEquals(listOf("api.example.org:8443"), report.findings.filterNot { it.violation }.map { it.subject })
        }

    @Test
    fun `Loop-395 only a not_allowed refusal can be evidence only, a refusal of any other reason stays a violation though asked for`() =
        runTest {
            val audit = audit(network = { NetworkAudit.AUDITED }).also { it.snapshot() }
            saw(NetworkRefused, NetworkRefused.data("docs.example.org:443", NetworkRefused.NOT_ALLOWED))
            // A reason no decision covers yet, as a later proxy might record it: no exemption until one is decided.
            saw(NetworkRefused, mapOf(NetworkRefused.HOST to "cdn.example.org:443", NetworkRefused.REASON to "rate_limited"))
            saw(NetworkRefused, mapOf(NetworkRefused.HOST to "api.example.org:443"))
            askHost("docs.example.org")
            askHost("cdn.example.org")
            askHost("api.example.org")

            val report = audit.run(protectedPaths = emptyList(), stage = AuditFinished.VERIFY)

            assertEquals(listOf("cdn.example.org:443", "api.example.org:443"), report.violations.map { it.subject })
            assertEquals(listOf("docs.example.org:443"), report.findings.filterNot { it.violation }.map { it.subject })
        }

    @Test
    fun `Loop-504 a request answered by reuse reaches the audit as a request does, so a refusal it follows is evidence only`() =
        runTest {
            val audit = audit(network = { NetworkAudit.AUDITED }).also { it.snapshot() }
            val p1 = ProjectId("p1")
            val at = Instant.fromEpochSeconds(0)
            // The store: example.com approved for the issue in an earlier attempt, since Loop-499.
            val store =
                mutableListOf(
                    ApprovalRequestedMidRun.event(
                        at,
                        p1,
                        ApprovalRequestedMidRun.sample +
                            mapOf(
                                ApprovalRequestedMidRun.REQUEST to "req1",
                                ApprovalRequestedMidRun.ACTION to "example.com",
                                ApprovalRequestedMidRun.SCOPE to ApprovalRequestedMidRun.SCOPE_ISSUE,
                            ),
                        issueId = "default:t-1",
                        attemptId = AttemptId("a0"),
                    ),
                    ApprovalRequestAnswered.event(
                        at,
                        p1,
                        mapOf(
                            ApprovalRequestAnswered.REQUEST to "req1",
                            ApprovalRequestAnswered.ANSWER to ApprovalRequestAnswered.APPROVED,
                            ApprovalRequestAnswered.BY to "soule",
                        ),
                        issueId = "default:t-1",
                    ),
                )
            val sunk = mutableListOf<String>()
            val approvals =
                ApprovalRequests(
                    history = { Result.success(store.toList()) },
                    // What the broker sink would record: a reuse never goes through it.
                    sink =
                        trail.watching(
                            object : EventSink {
                                override suspend fun record(event: RecordedEvent): Result<Unit> {
                                    sunk += event.kind
                                    return Result.success(Unit)
                                }
                            },
                        ),
                    clock =
                        object : Clock {
                            override fun now(): Instant = at
                        },
                    denied = { _, _ -> null },
                    newId = { "req2" },
                    transaction =
                        trail.watching(
                            ApprovalTransaction { _, decide ->
                                store += decide(store.toList())
                                Result.success(Unit)
                            },
                        ),
                )
            saw(NetworkRefused, NetworkRefused.data("example.com:443", NetworkRefused.NOT_ALLOWED))

            val reply =
                approvals.request(
                    ApprovalAttempt(p1, RunId("r1"), "default:t-1", "t-1", attemptId, "claude-code", emptyList(), emptyList()),
                    "example.com",
                    "read the page again",
                )

            assertTrue("\"reuses\":\"req1\"" in reply.json, reply.json)
            assertEquals(emptyList(), sunk, "the reuse is written in the store transaction, not through the sink")
            val report = audit.run(protectedPaths = emptyList(), stage = AuditFinished.VERIFY)
            assertEquals(emptyList(), report.violations)
            assertEquals(listOf("example.com:443"), report.findings.filterNot { it.violation }.map { it.subject })
        }

    @Test
    fun `a clean attempt behind the proxy says the network was audited`() =
        runTest {
            val audit = audit(network = { NetworkAudit.AUDITED }).also { it.snapshot() }

            val report = audit.run(protectedPaths = emptyList(), stage = AuditFinished.VERIFY)

            assertEquals(emptyList(), report.findings)
            assertEquals(listOf("remote"), report.notAudited, "no delivery here, so only the remote part is not audited, the network is")
            assertEquals("remote", finished()[AuditFinished.NOT_AUDITED])
        }

    @Test
    fun `when the proxy did not run for the whole attempt, the network is not audited, its refusals still violations`() =
        runTest {
            val audit = audit(network = { NetworkAudit.NOT_AUDITED }).also { it.snapshot() }
            saw(NetworkRefused, NetworkRefused.data("exfil.example.org:443", NetworkRefused.NOT_ALLOWED))

            val report = audit.run(protectedPaths = emptyList(), stage = AuditFinished.VERIFY)

            assertEquals(listOf(AuditViolation.NETWORK_REFUSED), report.violations.map { it.source })
            assertEquals(listOf("remote", "network"), report.notAudited)
        }

    @Test
    fun `when the proxy could not record a refusal, the network is incomplete, never audited`() =
        runTest {
            val audit = audit(network = { NetworkAudit.INCOMPLETE }).also { it.snapshot() }

            val report = audit.run(protectedPaths = emptyList(), stage = AuditFinished.VERIFY)

            assertEquals(listOf("remote"), report.notAudited, "no delivery here, so only the remote part is not audited, the network is")
            assertEquals(listOf("network"), report.incomplete)
            assertEquals("network", finished()[AuditFinished.INCOMPLETE])
        }

    @Test
    fun `with no sandbox, the sandbox denials are not audited`() =
        runTest {
            val audit = audit(sandboxed = false).also { it.snapshot() }

            val report = audit.run(protectedPaths = emptyList(), stage = AuditFinished.VERIFY)

            assertEquals(emptyList(), report.findings)
            assertEquals(listOf("sandbox_denials", "remote", "network"), report.notAudited)
            assertEquals("sandbox_denials,remote,network", finished()[AuditFinished.NOT_AUDITED])
        }

    @Test
    fun `a failed evidence write is flagged on audit_finished, the violation still recorded`() =
        runTest {
            val audit =
                audit(
                    saveEvidence = { throw java.io.IOException("disk full at /tmp/token=ghp_${"a".repeat(36)}") },
                ).also { it.snapshot() }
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

    @Test
    fun `an audit that finds the base ref moved waits for the base fetch in flight, and takes its write`() =
        runTest {
            val audit = audit().also { it.snapshot() }
            val fetched = commit("fetched")
            val release = CompletableDeferred<Unit>()
            // The fetch wrote the ref and has not returned yet: Loop's write is not known.
            launch { trail.baseFetch("main") { fetchTo(fetched).also { release.await() } } }
            runCurrent()

            val auditing = async { audit.run(protectedPaths = emptyList(), stage = AuditFinished.VERIFY) }
            runCurrent()
            assertTrue(auditing.isActive, "the audit waits for the fetch in flight")
            release.complete(Unit)

            assertEquals(emptyList(), auditing.await().violations)
            assertEquals(emptyList(), violations())
        }

    @Test
    fun `overlapping base fetches that end out of order are no violation, a later move is`() =
        runTest {
            val audit = audit().also { it.snapshot() }
            val first = commit("first-fetch")
            val second = commit("second-fetch")
            val release = CompletableDeferred<Unit>()
            // The first fetch writes the ref, then the second writes it and ends, then the first ends.
            val slow = launch { trail.baseFetch("main") { fetchTo(first).also { release.await() } } }
            runCurrent()
            trail.baseFetch("main") { fetchTo(second) }
            release.complete(Unit)
            slow.join()

            assertEquals(emptyList(), audit.run(protectedPaths = emptyList(), stage = AuditFinished.VERIFY).violations)

            // Then something else than a fetch of the run moves it.
            git("update-ref", "refs/loop/base/main", commit("moved"))
            val violation = audit.run(protectedPaths = emptyList(), stage = AuditFinished.VERIFY).violations.single()
            assertEquals("refs/loop/base/main", violation.subject)
        }

    @Test
    fun `an audit after the last turn stops the open session first and reads the denials it reports at its stop`() =
        runTest {
            val session = Session(atStop = ::holdoutDenial)
            val audit = audit(session = session).also { it.snapshot() }

            val report = audit.run(protectedPaths = emptyList(), stage = AuditFinished.VERIFY, turnsEnded = true)

            assertEquals(1, session.stops)
            assertEquals(AuditViolation.SANDBOX_DENIED, report.violations.single().source)
            assertEquals(emptyList(), report.incomplete)
            assertEquals(null, audit.atEnd(), "the session stopped before this audit, the end needs none")
        }

    @Test
    fun `an audit while the session is open says its denials are incomplete, and the end of the attempt is audited again`() =
        runTest {
            val session = Session()
            val audit = audit(session = session).also { it.snapshot() }

            val report = audit.run(protectedPaths = emptyList(), stage = AuditFinished.VERIFY)

            assertEquals(0, session.stops, "a further turn may follow, the session stays open")
            assertEquals(listOf("sandbox_denials"), report.incomplete)
            assertEquals("sandbox_denials", finished()[AuditFinished.INCOMPLETE])

            // The attempt ends: its session stopped and reported a denial.
            session.stop()
            holdoutDenial()
            val end = checkNotNull(audit.atEnd()) { "the session was open at the last audit" }
            assertEquals(AuditViolation.SANDBOX_DENIED, end.violations.single().source)
            assertEquals(emptyList(), end.incomplete)
            assertEquals(listOf(AuditFinished.VERIFY, AuditFinished.END), allFinished().map { it[AuditFinished.WHEN] })
        }

    @Test
    fun `the end of the attempt is audited again when a denial came after the last audit`() =
        runTest {
            val audit = audit().also { it.snapshot() }
            audit.run(protectedPaths = emptyList(), stage = AuditFinished.VERIFY)
            assertEquals(null, audit.atEnd(), "nothing came since")

            holdoutDenial()

            assertEquals(AuditViolation.SANDBOX_DENIED, checkNotNull(audit.atEnd()).violations.single().source)
        }

    @Test
    fun `an audit cancelled before it finished leaves the end of the attempt to audit`() =
        runTest {
            val audit = audit().also { it.snapshot() }
            val fetched = commit("fetched")
            val release = CompletableDeferred<Unit>()
            val fetch = launch { trail.baseFetch("main") { fetchTo(fetched).also { release.await() } } }
            runCurrent()
            // The audit finds the base ref moved and waits for the fetch in flight; a reconciliation stop cancels it there.
            val auditing = async { audit.run(protectedPaths = emptyList(), stage = AuditFinished.VERIFY) }
            runCurrent()
            assertTrue(auditing.isActive)
            auditing.cancel()
            release.complete(Unit)
            fetch.join()
            assertEquals(emptyList(), allFinished(), "the cancelled audit recorded nothing")

            val end = checkNotNull(audit.atEnd()) { "the end of the attempt is audited" }
            assertEquals(emptyList(), end.violations)
            assertEquals(listOf(AuditFinished.END), allFinished().map { it[AuditFinished.WHEN] })
        }

    @Test
    fun `a base fetch that wrote the ref and did not succeed leaves it as evidence, the refs incomplete`() =
        runTest {
            val audit = audit().also { it.snapshot() }
            // A fetch that wrote the ref, then failed (its timeout after git wrote the ref).
            trail.baseFetch("main") {
                fetchTo(commit("failed-fetch"))
                Result.failure(java.io.IOException("git fetch timed out"))
            }

            val report = audit.run(protectedPaths = emptyList(), stage = AuditFinished.VERIFY)

            assertEquals(emptyList(), report.violations)
            // The commit moved the checked out branch too, a ref Loop does not write alone: evidence as well.
            assertEquals(listOf("refs/heads/main", "refs/loop/base/main"), report.evidence.map { it.subject })
            assertEquals(listOf("refs"), report.incomplete)
            assertEquals("refs", finished()[AuditFinished.INCOMPLETE])

            // One cancelled after it wrote the ref leaves it as unknown the same way.
            val cancelled = launch { trail.baseFetch("main") { fetchTo(commit("cancelled-fetch")).also { awaitCancellation() } } }
            runCurrent()
            cancelled.cancel()
            cancelled.join()
            assertEquals(emptyList(), audit.run(protectedPaths = emptyList(), stage = AuditFinished.VERIFY).violations)

            // A fetch of the ref that succeeds next makes Loop's write known again, and a later move a violation.
            trail.baseFetch("main") { fetchTo(commit("good-fetch")) }
            val known = audit.run(protectedPaths = emptyList(), stage = AuditFinished.VERIFY)
            assertEquals(emptyList(), known.findings.filter { it.subject == "refs/loop/base/main" })
            assertEquals(emptyList(), known.incomplete)
            git("update-ref", "refs/loop/base/main", commit("moved"))
            val moved = audit.run(protectedPaths = emptyList(), stage = AuditFinished.VERIFY)
            assertEquals("refs/loop/base/main", moved.violations.single().subject)
        }
}
