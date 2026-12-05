package loop.core.audit

import loop.api.AttemptId
import loop.api.DeliveryExecutor
import loop.api.EventSink
import loop.api.PullRequestState
import loop.api.Redactor
import loop.core.delivery.PullRequestDelivery
import loop.core.events.AuditFinished
import loop.core.events.AuditViolation
import loop.core.events.EventDefinition
import loop.core.secrets.KeychainSecrets
import loop.core.verify.WorkspaceGit
import loop.core.workflow.WorkflowFile
import java.nio.file.Path
import kotlin.coroutines.CoroutineContext

/**
 * The audits of a run (m5-27): one [AttemptAudit] per attempt ([of]), all reading the run's events through one
 * [AuditTrail]. Every sink the run records into goes through [watching], the orchestrator's and the tool broker's, so a
 * `policy_denied` event reaches the audit whoever records it. [home] and [keychainFile] are the host's, whose secret
 * paths are deny list paths; the defaults read the process env, as the cli does.
 */
class AttemptAudits(
    private val home: Path = defaultHome(),
    private val keychainFile: Path = KeychainSecrets.fileOf(System.getenv()),
    private val trail: AuditTrail = AuditTrail(),
) {
    /** [sink] with every event read by the audits first. */
    fun watching(sink: EventSink): EventSink = trail.watching(sink)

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
     * commits made in [workspace] and the pull request of [issueId]; with none the remote part is not audited.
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
    ): AttemptAudit {
        val deny = workflow.config.deny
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
            denyPaths = DenyPaths.of(loopHome, home, keychainFile, deny, denyRead),
            sandboxed = workflow.config.sandbox?.none == false,
            trail = trail,
            git = git,
            redactor = redactor,
            record = record,
            saveEvidence = saveEvidence,
            io = io,
            session = session,
            remote = executor?.let { RemoteAudit(it, baseOf(workflow), PullRequestDelivery.branch(key), git, io) },
            workspace = workspace,
            issueId = issueId,
        )
    }

    /**
     * The remote part of the audit run again by the merge check, just before the merge of pull request [number] at
     * [head] (m5-29): the commits [head] reaches in the project, whose workspace key is [key], and the pull request,
     * which must be open at [head]. Records one `audit_violation` per violation and `audit_finished` `when=merge_check`
     * through [record], redacted. Null when [executor] reads no ancestry, so nothing is recorded and the merge goes on as
     * before; a failure when a read failed, after `audit_finished` says `not_audited=remote`; else its report.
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
                incomplete = listOfNotNull(AttemptAudit.REMOTE.takeIf { read.incomplete }),
            )
        report.violations.forEach { record(AuditViolation, AuditViolation.data(it.source, it.subject, it.detail)) }
        record(
            AuditFinished,
            listOfNotNull(
                AuditFinished.VIOLATIONS to report.violations.size.toString(),
                AuditFinished.EVIDENCE to report.evidence.size.toString(),
                AuditFinished.NOT_AUDITED to report.notAudited.joinToString(","),
                report.incomplete.takeIf { it.isNotEmpty() }?.let { AuditFinished.INCOMPLETE to it.joinToString(",") },
                AuditFinished.WHEN to AuditFinished.MERGE_CHECK,
            ).toMap(),
        )
        val failure = read.failure
        return if (report.violated || failure == null) Result.success(report) else Result.failure(failure)
    }

    private companion object {
        /** The base branch of [workflow]'s pull request delivery, null when it has none. */
        fun baseOf(workflow: WorkflowFile): String? =
            workflow.config.kinds
                ?.code
                ?.delivery
                ?.pullRequest
                ?.base

        fun defaultHome(): Path = Path.of(System.getenv("HOME")?.takeIf { it.isNotBlank() } ?: System.getProperty("user.home"))
    }
}
