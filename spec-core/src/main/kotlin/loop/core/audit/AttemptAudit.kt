package loop.core.audit

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import loop.api.AttemptId
import loop.api.DenyClass
import loop.api.RecordedEvent
import loop.api.Redactor
import loop.core.approvals.ApprovalKind
import loop.core.approvals.AttemptDenials
import loop.core.delivery.MergeCheck
import loop.core.delivery.PullRequestDelivery
import loop.core.events.ApprovalRequestedMidRun
import loop.core.events.AuditFinished
import loop.core.events.AuditViolation
import loop.core.events.BaseFetched
import loop.core.events.Delivery
import loop.core.events.EventDefinition
import loop.core.events.NetworkRefused
import loop.core.events.PolicyDenied
import loop.core.events.SandboxDenialsIncomplete
import loop.core.events.SandboxDenied
import loop.core.events.Verdict
import loop.core.sandbox.DenyList
import loop.core.sandbox.HostPattern
import loop.core.verify.Verification
import loop.core.verify.WorkspaceFingerprint
import loop.core.verify.WorkspaceGit
import java.io.IOException
import java.nio.file.Path
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.cancellation.CancellationException

/**
 * The local audit of one attempt (m5-27, PLAN 11.2 layer 4, stories 159 and 160). It needs no model. [snapshot] reads the
 * project's refs before the agent's first turn; [run] audits the attempt, as a phase of its verification after the
 * holdouts, or on its own at the end of an attempt that ended without a result. Each finding has its source:
 *
 * - **Refs.** Only the refs Loop alone writes in the [project] can be a violation (`docs/workspaces.md`):
 *   `refs/heads/loop/<key>` ([branchAudited], false in `hooks` mode, where it is the worktree's own branch),
 *   `refs/loop/base/<base>`, `refs/loop/workspace/<key>` and `refs/loop/workspace-base/<key>`, each where Loop last wrote it:
 *   as at the snapshot, or at Loop's own write since, which the base fetches of the run ([AuditTrail.baseWrites]) and the
 *   attempt's events say. Any other moved ref is evidence only, since the operator's own writes (a `git pull`, a branch)
 *   cannot be told from an agent's (ADR 0002).
 * - **Protected files.** The protected paths the verification's `diff_policy` checks found, reused, never run again.
 * - **Tried violations.** A `policy_denied` event whose deny list id is of the class violation; a `sandbox_denied` event
 *   of a deny list path or executable ([denyPaths]); a `network_refused` event of the network proxy (m5-33), but for the
 *   refusal of a host off the allow list that the attempt could not ask for, the workflow listing no
 *   `sandbox.network.ask` host ([networkAskListed] false), or that it asked for with `request_approval` after the
 *   refusal (Loop-291). Any other denial is evidence only.
 * - **Remote** ([remote], m5-29): the commits made in the [workspace] and the issue's pull request on GitHub, against
 *   Loop's own deliveries of the issue [issueId] in this run ([AuditTrail.delivered]). With no [remote], or a read that
 *   fails, the remote part is not audited ([REMOTE]), never passed.
 * - **Network** is audited only when the attempt's network proxy ran for the whole attempt ([network]): it is the
 *   only way out of the agent's and the checks' profiles, so its refusals are every host that was tried off the allow
 *   list. When one of them could not be recorded, the network is incomplete. Like the sandbox's denials, the proxy's
 *   record is what Loop saw: without the proxy for the whole attempt the report says network not audited, never that no
 *   call left the allow list.
 * - **Sandbox denials** are not audited when no sandbox wraps the attempt's processes ([sandboxed] false, `kind: none` or
 *   no `sandbox:` key): no `sandbox_denied` event can come, so none read proves nothing.
 * - **The guard** ([guard], m5-36), when the workflow names one, reads the findings and may raise a gray one, a finding
 *   that only goes to the evidence, to a violation. It never lowers a violation ([AuditGuard]). Its question carries the
 *   issue's [issueId] and [identifier] (m5-41), and it reads the issue's [title], the [runner] kind and the attempt's
 *   denials (m5-44).
 *
 * The gray denial findings of the same source, subject and operation are one finding with their count (m5-41): an agent
 * that is denied the same thing a thousand times makes one finding, not a thousand.
 *
 * A sandbox denial list is best effort (m5-38): `sandbox_denials_incomplete` makes the report say the list is
 * incomplete, and no denial read is never taken as proof that nothing was denied. A runner that keeps one process per
 * session reports its denials at the session's stop ([session]): an audit after which no turn can follow stops the
 * session first, and one run while the session stays open says the list is incomplete and leaves the end of the attempt
 * to audit again. The audit records `audit_finished` with
 * the counts and one `audit_violation` per violation, and saves its findings as evidence, all redacted. A failed evidence
 * write keeps no file and says so on `audit_finished` ([AuditFinished.EVIDENCE_FAILED]).
 */
class AttemptAudit(
    val attemptId: AttemptId,
    private val project: Path,
    private val key: String,
    private val branchAudited: Boolean,
    private val deny: DenyList,
    private val denyPaths: DenyPaths,
    /** True when a sandbox wraps the attempt's processes, so their denials reach the audit as `sandbox_denied` events. */
    private val sandboxed: Boolean,
    private val trail: AuditTrail,
    private val git: WorkspaceGit,
    private val redactor: Redactor,
    private val record: suspend (EventDefinition, Map<String, String>) -> Unit,
    /** Saves the evidence text and returns its reference, null when none is kept. Throws on a failed write. */
    private val saveEvidence: (String) -> String? = { null },
    private val io: CoroutineContext = Dispatchers.IO,
    /** The agent's session of the attempt, [AuditedSession.NONE] for a runner with none. */
    private val session: AuditedSession = AuditedSession.NONE,
    /**
     * [NetworkAudit.AUDITED] when the attempt's network proxy ran from before the agent's first turn until now, never
     * failed, so every connection out of the profiles went through it, and recorded every refusal (m5-33);
     * [NetworkAudit.INCOMPLETE] when it ran so but a refusal could not be recorded; [NetworkAudit.NOT_AUDITED] with no
     * proxy, `kind: none` or no `sandbox:` key.
     */
    private val network: () -> NetworkAudit = { NetworkAudit.NOT_AUDITED },
    /** The remote part (m5-29), null when the attempt has no delivery to read GitHub through. */
    private val remote: RemoteAudit? = null,
    /** The attempt's workspace, whose head the remote part reads. */
    private val workspace: Path? = null,
    /** The issue of the attempt, whose deliveries in this run the remote part judges the pull request against. */
    private val issueId: String? = null,
    /** The identifier of the issue [issueId], which the guard's question carries with it (m5-41). */
    private val identifier: String? = null,
    /** The guard of the gray findings (m5-36), null with no `guard:`: the findings then stay as the audit found them. */
    private val guard: AuditGuard? = null,
    /** The title of the issue [issueId] and the attempt's runner kind, which the guard reads (m5-44). */
    private val title: String = "",
    private val runner: String = "",
    /** True when the workflow lists `sandbox.network.ask` hosts, so a refused host may be one the agent could have asked for. */
    private val networkAskListed: Boolean = true,
) {
    /** The project's refs at the [snapshot], by name; null before it, or when they could not be read. */
    private var before: Map<String, String>? = null

    /** The refs Loop alone writes for this attempt's workspace key, beside the `refs/loop/base/` prefix. */
    private val keyRefs: Set<String> =
        setOfNotNull(
            "$BRANCH_PREFIX$key".takeIf { branchAudited },
            "$WORKSPACE_PREFIX$key",
            "$WORKSPACE_BASE_PREFIX$key",
        )

    /** True once [snapshot] ran, so the agent may have run. */
    private var opened = false

    /**
     * True when the last [run] finished after the attempt's last turn, with no session open, so the end of the attempt
     * needs no audit of its own. Set only once its `audit_finished` is recorded: a cancelled run leaves the end to audit.
     */
    private var covered = false

    /** The denial events of the attempt the last finished [run] read; one more makes the end of the attempt audited again. */
    private var denialsRead = 0

    /**
     * Reads the project's refs, before the agent's first turn, and starts keeping the attempt's events. It waits for no
     * base fetch: a fetch in flight leaves a base ref at its commit before or after, and the audit takes either.
     */
    suspend fun snapshot() {
        trail.open(attemptId)
        before = refs().getOrNull()
        opened = true
    }

    /** A turn of the agent ran since the last [run]: the end of the attempt is audited again. */
    fun turnRan() {
        covered = false
    }

    /**
     * The audit of an attempt at its end, on its own: none when the agent never ran, or when the last [run], which a
     * verification ran, came after the last turn with no session open and no denial event came since.
     */
    suspend fun atEnd(): AuditReport? {
        if (!opened) return null
        if (covered && denials(trail.events(attemptId)) == denialsRead) return null
        return run(protectedPaths = null, stage = AuditFinished.END)
    }

    /** Drops what the trail kept of the attempt, at its end. */
    fun close() {
        trail.forget(attemptId)
    }

    /**
     * Audits the attempt: [protectedPaths] are the protected paths its verification's `diff_policy` checks found, null
     * when none ran; [stage] is [AuditFinished.VERIFY] or [AuditFinished.END]. [turnsEnded] is true when no turn of the
     * agent can follow: a sandboxed attempt's open session is then stopped first, so the denials its process reports at
     * its stop are read. Records the events, saves the evidence when it found something, and returns the report.
     */
    suspend fun run(
        protectedPaths: List<String>?,
        stage: String,
        turnsEnded: Boolean = false,
    ): AuditReport {
        if (turnsEnded && sandboxed && session.open) session.stop()
        val sessionOpen = sandboxed && session.open
        val events = trail.events(attemptId)
        val findings = mutableListOf<AuditFinding>()
        val notAudited = mutableListOf<String>()
        val incomplete = mutableListOf<String>()
        when (val refs = refFindings(events)) {
            null -> notAudited += REFS
            else -> {
                findings += refs.findings
                if (refs.unknownWrite) incomplete += REFS
            }
        }
        if (protectedPaths == null) {
            notAudited += PROTECTED_FILES
        } else {
            findings += protectedPaths.map { AuditFinding(AuditViolation.PROTECTED_FILES, it, PROTECTED_DETAIL, violation = true) }
        }
        findings += grouped(events.mapIndexedNotNull { index, event -> denialFinding(event, events.subList(index + 1, events.size)) })
        if (!sandboxed) notAudited += SANDBOX_DENIALS
        if (sessionOpen || events.any { it.kind == SandboxDenialsIncomplete.name }) incomplete += SANDBOX_DENIALS
        val remoteRead = remoteRead()
        findings += remoteRead?.findings.orEmpty()
        if (remoteRead?.audited != true) notAudited += REMOTE
        if (remoteRead?.incomplete == true) incomplete += REMOTE
        when (network()) {
            NetworkAudit.NOT_AUDITED -> notAudited += NETWORK
            NetworkAudit.INCOMPLETE -> incomplete += NETWORK
            NetworkAudit.AUDITED -> Unit
        }
        val read =
            findings.map {
                it.copy(
                    subject = redactor.redact(it.subject),
                    detail = redactor.redact(it.detail),
                    operation = redactor.redact(it.operation),
                )
            }
        // m5-36: the guard may raise a gray finding to a violation, never lower one.
        val facts = AuditFacts(title, runner, AttemptDenials.of(events, attemptId))
        val reviewed = guard?.review(read, attemptId, issueId, identifier, facts, record) ?: AuditGuard.Reviewed(read, 0)
        val redacted = reviewed.findings
        val report = AuditReport(redacted, notAudited, incomplete, guardUnread = reviewed.unread)
        val saved = if (redacted.isEmpty()) null else save(report, stage)
        val evidenceFile = saved?.getOrNull()
        val evidenceFailed = saved?.exceptionOrNull()?.let { error -> redactor.redact("cannot write the evidence: ${error.describe()}") }
        val remoteFailed = remoteRead?.failure?.let { error -> redactor.redact(error.describe()) }
        report.violations.forEach { record(AuditViolation, AuditViolation.data(it.source, it.subject, it.detail)) }
        record(
            AuditFinished,
            listOfNotNull(
                AuditFinished.VIOLATIONS to report.violations.size.toString(),
                AuditFinished.EVIDENCE to report.evidence.size.toString(),
                notAudited.takeIf { it.isNotEmpty() }?.let { AuditFinished.NOT_AUDITED to it.joinToString(",") },
                incomplete.takeIf { it.isNotEmpty() }?.let { AuditFinished.INCOMPLETE to it.joinToString(",") },
                evidenceFile?.let { AuditFinished.EVIDENCE_FILE to it },
                evidenceFailed?.let { AuditFinished.EVIDENCE_FAILED to it.take(AuditFinished.EVIDENCE_FAILED_MAX) },
                remoteFailed?.let { AuditFinished.REMOTE_FAILED to it.take(AuditFinished.EVIDENCE_FAILED_MAX) },
                report.guardUnread.takeIf { it > 0 }?.let { AuditFinished.GUARD_UNREAD to it.toString() },
                AuditFinished.WHEN to stage,
            ).toMap(),
        )
        covered = !sessionOpen
        denialsRead = denials(events)
        return report.copy(evidenceFile = evidenceFile)
    }

    /**
     * The findings of the moved refs, null when the refs could not be read now or at the snapshot. A base ref found away
     * from where Loop wrote it may be one a fetch of the run is writing: the refs are then read and compared again with no
     * base fetch in flight ([AuditTrail.readingBases]), and only that second read can make it a violation. A base ref a
     * fetch of the run may have written with no known commit ([AuditTrail.baseUnknown]) is evidence, the refs incomplete.
     */
    private suspend fun refFindings(events: List<RecordedEvent>): RefRead? {
        val before = before ?: return null
        val first = refFindings(before, events) ?: return null
        if (first.findings.none { it.violation && it.subject.startsWith(BASE_PREFIX) }) return first
        return trail.readingBases { refFindings(before, events) }
    }

    private suspend fun refFindings(
        before: Map<String, String>,
        events: List<RecordedEvent>,
    ): RefRead? {
        val after = refs().getOrElse { return null }
        val wrote = loopWrites(events)
        var unknownWrite = false
        val findings =
            (before.keys + after.keys).sorted().mapNotNull { ref ->
                val was = before[ref]
                val now = after[ref]
                if (was == now) return@mapNotNull null
                val loopOnly = ref in keyRefs || ref.startsWith(BASE_PREFIX)
                if (loopOnly && now != null && now.lowercase() in wrote(ref)) return@mapNotNull null
                val unknown = ref.startsWith(BASE_PREFIX) && trail.baseUnknown(ref)
                if (unknown) unknownWrite = true
                val detail =
                    when {
                        was == null -> "created at $now"
                        now == null -> "deleted, it was at $was"
                        else -> "moved from $was to $now"
                    }
                val where =
                    when {
                        unknown -> ", where a base fetch of the run that did not succeed may have written it"
                        loopOnly -> ", not where Loop last wrote it"
                        else -> ", a ref Loop does not write alone"
                    }
                AuditFinding(AuditViolation.REFS, ref, detail + where, violation = loopOnly && !unknown, operation = detail)
            }
        return RefRead(findings, unknownWrite)
    }

    /** The findings of one read of the refs; [unknownWrite] when a base ref may hold a write of the run Loop does not know. */
    private class RefRead(
        val findings: List<AuditFinding>,
        val unknownWrite: Boolean,
    )

    /** What the remote part read of the [workspace]'s head, null when the attempt has no remote part or no workspace. */
    private suspend fun remoteRead(): RemoteAudit.Read? {
        val remote = remote ?: return null
        val workspace = workspace ?: return null
        val delivered = RemoteAudit.Delivered.of(issueId?.let(trail::delivered).orEmpty(), PullRequestDelivery.branch(key))
        return remote.run(project, key, workspace, "HEAD", delivered)
    }

    /** How many denial events [events] hold. */
    private fun denials(events: List<RecordedEvent>): Int = events.count { it.kind in DENIALS }

    /**
     * Where Loop wrote each of its refs since the snapshot, as the base fetches of the run and this attempt's events say,
     * empty for a ref it did not write.
     */
    private fun loopWrites(events: List<RecordedEvent>): (String) -> Set<String> {
        val ownBase = events.lastOrNull { it.kind == BaseFetched.name }?.data?.get(Delivery.SHA)
        val imported =
            events
                .lastOrNull { it.kind == Verdict.name && it.data[Verdict.VERDICT] == Verification.VERIFIED }
                ?.data
                ?.get(Verdict.FINGERPRINT)
                ?.let(WorkspaceFingerprint::committedHead)
        return { ref ->
            when {
                ref.startsWith(BASE_PREFIX) -> trail.baseWrites(ref)
                ref == "$WORKSPACE_BASE_PREFIX$key" -> setOfNotNull(ownBase?.lowercase())
                ref == "$BRANCH_PREFIX$key" -> setOfNotNull(imported?.lowercase())
                else -> emptySet()
            }
        }
    }

    /** The finding of a denial event, null for another event; [later] are the attempt's events recorded after it. */
    private fun denialFinding(
        event: RecordedEvent,
        later: List<RecordedEvent>,
    ): AuditFinding? =
        when (event.kind) {
            PolicyDenied.name -> {
                val id = event.data[PolicyDenied.ID] ?: DenyList.OTHER
                val violation = deny.entries.firstOrNull { it.id == id }?.denyClass == DenyClass.Violation
                val runner = event.data[PolicyDenied.RUNNER] ?: "runner"
                val detail = "the $runner policy denied ${event.data[PolicyDenied.COMMAND].orEmpty()}"
                val command = event.data[PolicyDenied.COMMAND].orEmpty()
                AuditFinding(AuditViolation.POLICY_DENIED, id, detail, violation, command, firstSeen = event.ts, lastSeen = event.ts)
            }
            SandboxDenied.name -> {
                val target = event.data[SandboxDenied.TARGET].orEmpty()
                val process = event.data[SandboxDenied.PROCESS] ?: "process"
                val operation = event.data[SandboxDenied.OPERATION]
                val detail = "the sandbox denied the $process ${operation ?: "an operation"}"
                AuditFinding(
                    AuditViolation.SANDBOX_DENIED,
                    target,
                    detail,
                    denyPaths.matches(target),
                    operation.orEmpty(),
                    firstSeen = event.ts,
                    lastSeen = event.ts,
                )
            }
            NetworkRefused.name -> {
                val host = event.data[NetworkRefused.HOST].orEmpty()
                val offList = "the network proxy refused a connection to a host off the allow list"
                val (detail, violation) =
                    when {
                        event.data[NetworkRefused.REASON] == NetworkRefused.LOCAL_ADDRESS ->
                            "the network proxy refused an approved host whose name resolves to an address that is not public" to true
                        !networkAskListed -> "$offList, with no sandbox.network.ask host to ask for" to false
                        askedAfter(host, later) -> "$offList, which the attempt then asked for with request_approval" to false
                        else -> offList to true
                    }
                AuditFinding(AuditViolation.NETWORK_REFUSED, host, detail, violation, firstSeen = event.ts, lastSeen = event.ts)
            }
            else -> null
        }

    /**
     * Whether one of [later], the attempt's events after a refusal of [refused] (`host:port`), is a `request_approval` of
     * this attempt for a host that covers it (Loop-291), whatever its answer.
     */
    private fun askedAfter(
        refused: String,
        later: List<RecordedEvent>,
    ): Boolean {
        val (host, port) = HostPattern.normalize(refused) ?: return false
        if (port == null) return false
        return later.any { event ->
            event.kind == ApprovalRequestedMidRun.name &&
                event.attemptId == attemptId &&
                ApprovalKind.of(event.data[ApprovalRequestedMidRun.ACTION_KIND]) == ApprovalKind.Host &&
                event.data[ApprovalRequestedMidRun.ACTION]?.let(HostPattern::parse)?.matches(host, port) == true
        }
    }

    /**
     * [findings] of denial events with the gray findings of the same source, subject and operation made one (m5-41), at
     * the place of the first, with their count and the first and last time seen; its detail says how many times when more
     * than once. A violation is never merged and stays a finding of its own.
     */
    private fun grouped(findings: List<AuditFinding>): List<AuditFinding> {
        val out = mutableListOf<AuditFinding>()
        val at = mutableMapOf<AuditFinding.Fingerprint, Int>()
        findings.forEach { finding ->
            val index = if (finding.violation) null else at[finding.fingerprint]
            if (index == null) {
                if (!finding.violation) at[finding.fingerprint] = out.size
                out += finding
            } else {
                val group = out[index]
                out[index] =
                    group.copy(
                        count = group.count + finding.count,
                        firstSeen = listOfNotNull(group.firstSeen, finding.firstSeen).minOrNull(),
                        lastSeen = listOfNotNull(group.lastSeen, finding.lastSeen).maxOrNull(),
                    )
            }
        }
        return out.map { finding ->
            if (finding.count == 1) {
                finding
            } else {
                val seen = listOfNotNull(finding.firstSeen, finding.lastSeen).takeIf { it.size == 2 }
                val span = seen?.let { (first, last) -> " from $first to $last" }.orEmpty()
                finding.copy(detail = "${finding.detail}, ${finding.count} times$span")
            }
        }
    }

    /** The project's refs by name, with their objects. */
    private suspend fun refs(): Result<Map<String, String>> =
        try {
            val outcome = withContext(io) { git.run(project, "for-each-ref", "--format=%(objectname) %(refname)") }
            if (outcome.code != 0) {
                Result.failure(IOException("git for-each-ref failed in $project: ${outcome.firstLine()}"))
            } else {
                Result.success(
                    outcome.stdout
                        .lineSequence()
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .associate { line -> line.substringAfter(' ') to line.substringBefore(' ') },
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }

    /**
     * Saves the evidence of [report]: its reference, null when none is kept, or the failure of the write, which never
     * stops the audit; the events still say it all.
     */
    private suspend fun save(
        report: AuditReport,
        stage: String,
    ): Result<String?> =
        try {
            Result.success(withContext(io) { saveEvidence(report.evidenceText(attemptId, stage)) })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }

    private fun Throwable.describe(): String = describe(this)

    companion object {
        const val BRANCH_PREFIX = "refs/heads/loop/"
        const val WORKSPACE_PREFIX = "refs/loop/workspace/"
        const val WORKSPACE_BASE_PREFIX = "refs/loop/workspace-base/"
        val BASE_PREFIX: String = MergeCheck.baseRef("")

        /** What [AuditReport.notAudited] and [AuditReport.incomplete] name. */
        const val REFS = "refs"
        const val PROTECTED_FILES = "protected_files"
        const val NETWORK = "network"
        const val SANDBOX_DENIALS = "sandbox_denials"
        const val REMOTE = "remote"

        /** The reason of a verdict refuted by the audit, and of the attempt it ends. */
        const val REASON = "audit"

        /**
         * The reason of an attempt whose session stopped for the audit of a result that ended its turns, when a turn
         * would follow all the same (a verified result whose move failed): no turn runs without its session.
         */
        const val SESSION_STOPPED = "session_stopped_for_audit"

        private val DENIALS = setOf(PolicyDenied.name, SandboxDenied.name, SandboxDenialsIncomplete.name, NetworkRefused.name)

        private const val PROTECTED_DETAIL = "the diff_policy check of the verification found a protected path touched"

        /** The message of [error], its class name when it has none. */
        internal fun describe(error: Throwable): String = error.message?.takeIf { it.isNotBlank() } ?: error::class.simpleName ?: "error"
    }
}

/** What the audit can say of an attempt's network (m5-33): the record of its network proxy, whole, partial or none. */
enum class NetworkAudit {
    /** No proxy ran for the whole attempt: the network was not audited. */
    NOT_AUDITED,

    /** The proxy ran for the whole attempt and recorded every refusal. */
    AUDITED,

    /** The proxy ran for the whole attempt, but a refusal could not be recorded (review round 1 of #277). */
    INCOMPLETE,
}
