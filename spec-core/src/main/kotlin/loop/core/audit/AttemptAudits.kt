package loop.core.audit

import loop.api.AttemptId
import loop.api.DeliveryError
import loop.api.DeliveryExecutor
import loop.api.EventSink
import loop.api.PullRequestState
import loop.api.Redactor
import loop.core.approvals.ApprovalTransaction
import loop.core.approvals.GuardFailure
import loop.core.approvals.GuardMode
import loop.core.approvals.GuardModel
import loop.core.approvals.GuardModels
import loop.core.delivery.PullRequestDelivery
import loop.core.events.AuditFinished
import loop.core.events.AuditViolation
import loop.core.events.EventDefinition
import loop.core.sandbox.DenyList
import loop.core.secrets.KeychainSecrets
import loop.core.verify.WorkspaceGit
import loop.core.workflow.WorkflowFile
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.CoroutineContext

/**
 * The audits of a run (m5-27): one [AttemptAudit] per attempt ([of]), all reading the run's events through one
 * [AuditTrail]. Every sink the run records into goes through [watching], the orchestrator's and the tool broker's, so a
 * `policy_denied` event reaches the audit whoever records it. [home] and [keychainFile] are the host's, whose secret
 * paths are deny list paths; they are always given: `loop run` (`RunCommand`) passes the owner's, and
 * [ofEmptyHome], for tests, an empty home (Loop-324). [networkAudited] tells what the audit
 * can say of the network of an attempt (m5-33, [loop.core.broker.NetworkProxyBroker.networkAudit]). [reviewedOpen] is
 * true for a workspace key once a merge risk reviewer ran there in this run with open outbound, for its model API,
 * outside any proxy (review round 2 of #277): the network of that workspace is then incomplete, at the merge check and
 * in the audits of its later attempts ([networkOf]). [guards] are the guard models (m5-36): an attempt of a workflow with
 * a `guard:` has its gray findings judged by it ([AuditGuard]); a guard whose runtime cannot run counts as one that failed.
 */
class AttemptAudits(
    val home: Path,
    val keychainFile: Path,
    private val trail: AuditTrail = AuditTrail(),
    private val networkAudited: (AttemptId) -> NetworkAudit = { NetworkAudit.NOT_AUDITED },
    private val reviewedOpen: (key: String) -> Boolean = { false },
    private val guards: GuardModels? = null,
) {
    /** [sink] with every event read by the audits first. */
    fun watching(sink: EventSink): EventSink = trail.watching(sink)

    /** [transaction] with every event it recorded read by the audits once it committed (Loop-504). */
    fun watching(transaction: ApprovalTransaction): ApprovalTransaction = trail.watching(transaction)

    /**
     * [executor], the pull request delivery of [workflow], whose base fetches the audits know of ([AuditTrail.fetching]):
     * the commit each wrote, and whether one is in flight. Every executor the run fetches the base through comes from here.
     */
    fun fetching(
        workflow: WorkflowFile,
        executor: DeliveryExecutor,
    ): DeliveryExecutor = trail.fetching(executor, baseOf(workflow))

    /**
     * The audit of [attemptId] of [workflow], whose project is the folder of `WORKFLOW.md` and whose workspace key is
     * [key]; [clones] is true when the workflow's workspaces are clones, so `refs/heads/loop/<key>` is a ref Loop alone
     * writes. [record] records an event of the attempt and [saveEvidence] saves the evidence text, returning its
     * reference. [session] is the agent's session of the attempt, which an audit after the last turn stops first.
     * [executor] is the workflow's pull request delivery, through which the remote part reads GitHub (m5-29), for the
     * commits made in [workspace] and the pull request of [issueId]; with none the remote part is not audited. The guard's
     * questions carry [issueId] and its [identifier] (m5-41), and the guard reads the issue's [title] and the workflow's
     * runner kind (m5-44).
     */
    fun of(
        attemptId: AttemptId,
        workflow: WorkflowFile,
        loopHome: Path,
        key: String,
        clones: Boolean,
        git: WorkspaceGit,
        redactor: Redactor,
        record: suspend (EventDefinition, Map<String, String>) -> Unit,
        saveEvidence: (String) -> String?,
        io: CoroutineContext,
        session: AuditedSession = AuditedSession.NONE,
        executor: DeliveryExecutor? = null,
        workspace: Path? = null,
        issueId: String? = null,
        identifier: String? = null,
        title: String = "",
    ): AttemptAudit {
        val deny = workflow.config.deny
        val sandboxed = workflow.config.sandbox?.none == false
        val denyRead =
            workflow.config.sandbox
                ?.denyRead
                .orEmpty()
        return AttemptAudit(
            attemptId = attemptId,
            project = workflow.path.toAbsolutePath().parent,
            key = key,
            branchAudited = clones,
            deny = deny,
            denyPaths = denyPaths(loopHome, deny, denyRead),
            sandboxed = sandboxed,
            trail = trail,
            git = git,
            redactor = redactor,
            record = record,
            saveEvidence = saveEvidence,
            io = io,
            session = session,
            network = { if (sandboxed) networkOf(networkAudited(attemptId), reviewedOpen(key)) else NetworkAudit.NOT_AUDITED },
            remote = executor?.let { RemoteAudit(it, baseOf(workflow), PullRequestDelivery.branch(key), git, io) },
            workspace = workspace,
            issueId = issueId,
            identifier = identifier,
            guard = guardOf(workflow, redactor),
            title = title,
            runner = workflow.runner.kind,
        )
    }

    /** The guard of the gray findings of [workflow] (m5-36), null with no `guard:` or no [guards], in its mode (m5-45). */
    private fun guardOf(
        workflow: WorkflowFile,
        redactor: Redactor,
    ): AuditGuard? {
        val config = workflow.config.guard ?: return null
        val model = config.model
        val guards = guards ?: return null
        val runtime =
            runCatching { guards.of(model) }.getOrNull()
                ?: GuardModel { Result.failure(GuardFailure("the runtime of the guard model $model cannot run")) }
        return AuditGuard(model, runtime, redactor, shadow = config.mode == GuardMode.Shadow)
    }

    /** The deny paths of an attempt under [loopHome]: the secrets of [home], [keychainFile], [denyRead] and [deny]. */
    internal fun denyPaths(
        loopHome: Path,
        deny: DenyList,
        denyRead: List<Path> = emptyList(),
    ): DenyPaths = DenyPaths.of(loopHome, home, keychainFile, deny, denyRead)

    /** Per issue, the head whose merge check last recorded the remote part not audited, so a repeat is recorded once. */
    private val notAuditedAt = ConcurrentHashMap<String, String>()

    /**
     * The remote part of the audit run again by the merge check, just before the merge of pull request [number] at
     * [head] (m5-29): the commits [head] reaches in the project, whose workspace key is [key], and the pull request,
     * which must be open at [head]. Records one `audit_violation` per violation and `audit_finished` `when=merge_check`
     * through [record], redacted. Null when [executor] reads no ancestry, so nothing is recorded and the merge goes on as
     * before; the report when it found a violation, or read everything and found none; else a failure, which refuses the
     * merge as [DeliveryExecutor.readsAncestry] promises: a GitHub read that fails keeps its own error, which may pass
     * with time, while a part it could not read whole ([RemoteAudit.Read.incomplete]) or a read of the project's git that
     * failed is [DeliveryError.Rejected], refused for good. A not audited read of the same [head] as the last one of the
     * issue records no second `audit_finished`. Once a merge risk reviewer ran in the workspace of [key] with open outbound
     * ([reviewedOpen]), the report says the network incomplete, which never refuses the merge by itself.
     */
    suspend fun beforeMerge(
        workflow: WorkflowFile,
        executor: DeliveryExecutor,
        issueId: String,
        key: String,
        head: String,
        number: Long,
        git: WorkspaceGit,
        redactor: Redactor,
        record: suspend (EventDefinition, Map<String, String>) -> Unit,
        io: CoroutineContext,
    ): Result<AuditReport>? {
        if (!executor.readsAncestry) return null
        val branch = PullRequestDelivery.branch(key)
        val project = workflow.path.toAbsolutePath().parent
        val delivered =
            RemoteAudit.Delivered
                .of(trail.delivered(issueId), branch)
                .copy(number = number, head = head, state = PullRequestState.Open)
        val read = RemoteAudit(executor, baseOf(workflow), branch, git, io).run(project, key, project, head, delivered)
        val findings = read.findings.map { it.copy(subject = redactor.redact(it.subject), detail = redactor.redact(it.detail)) }
        val report =
            AuditReport(
                findings,
                notAudited = listOfNotNull(AttemptAudit.REMOTE.takeUnless { read.audited }),
                incomplete =
                    listOfNotNull(AttemptAudit.REMOTE.takeIf { read.incomplete }, AttemptAudit.NETWORK.takeIf { reviewedOpen(key) }),
            )
        val failure = read.failure
        val refusal =
            when {
                report.violated -> null
                failure != null && read.local ->
                    DeliveryError.Rejected("cannot read the commits of $head in the project: ${AttemptAudit.describe(failure)}", failure)
                failure != null -> failure
                read.incomplete -> DeliveryError.Rejected("the remote part of the audit could not judge ${read.gaps.joinToString(", ")}")
                else -> null
            }
        val repeated = !read.audited && !report.violated && notAuditedAt.put(issueId, head) == head
        if (read.audited || report.violated) notAuditedAt.remove(issueId)
        if (!repeated) {
            val failed = failure?.let { redactor.redact(AttemptAudit.describe(it)).take(AuditFinished.EVIDENCE_FAILED_MAX) }
            report.violations.forEach { record(AuditViolation, AuditViolation.data(it.source, it.subject, it.detail)) }
            record(
                AuditFinished,
                listOfNotNull(
                    AuditFinished.VIOLATIONS to report.violations.size.toString(),
                    AuditFinished.EVIDENCE to report.evidence.size.toString(),
                    AuditFinished.NOT_AUDITED to report.notAudited.joinToString(","),
                    report.incomplete.takeIf { it.isNotEmpty() }?.let { AuditFinished.INCOMPLETE to it.joinToString(",") },
                    failed?.let { AuditFinished.REMOTE_FAILED to it },
                    AuditFinished.WHEN to AuditFinished.MERGE_CHECK,
                ).toMap(),
            )
        }
        return refusal?.let { Result.failure(it) } ?: Result.success(report)
    }

    companion object {
        /**
         * What the audit says of a network the proxy left as [proxy]: incomplete rather than audited once a merge risk
         * reviewer ran in the workspace with open outbound ([reviewedOpen]), which the proxy never saw.
         */
        internal fun networkOf(
            proxy: NetworkAudit,
            reviewedOpen: Boolean,
        ): NetworkAudit = if (proxy == NetworkAudit.AUDITED && reviewedOpen) NetworkAudit.INCOMPLETE else proxy

        /** The base branch of [workflow]'s pull request delivery, null when it has none. */
        private fun baseOf(workflow: WorkflowFile): String? =
            workflow.config.kinds
                ?.code
                ?.delivery
                ?.pullRequest
                ?.base

        /** A home folder that holds nothing, so no secret path of the owner is a deny path of [ofEmptyHome] (Loop-324). */
        val EMPTY_HOME: Path = Path.of("/var/empty")

        /**
         * The audits on [EMPTY_HOME] and the keychain file under it, for tests (Loop-324). No deny path sits under the
         * owner's home, so a test never stats the owner's secrets, which the check sandbox denies. `loop run` always
         * passes the owner's home and keychain file instead.
         */
        fun ofEmptyHome(
            networkAudited: (AttemptId) -> NetworkAudit = { NetworkAudit.NOT_AUDITED },
            reviewedOpen: (key: String) -> Boolean = { false },
        ): AttemptAudits =
            AttemptAudits(
                home = EMPTY_HOME,
                keychainFile = KeychainSecrets.fileOf(mapOf("HOME" to EMPTY_HOME.toString())),
                networkAudited = networkAudited,
                reviewedOpen = reviewedOpen,
            )
    }
}
