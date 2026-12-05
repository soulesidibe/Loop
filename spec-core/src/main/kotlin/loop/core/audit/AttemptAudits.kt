package loop.core.audit

import loop.api.AttemptId
import loop.api.DeliveryExecutor
import loop.api.EventSink
import loop.api.Redactor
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
 * paths are deny list paths; the defaults read the process env, as the cli does. [networkAudited] tells what the audit
 * can say of the network of an attempt (m5-33, [loop.core.broker.NetworkProxyBroker.networkAudit]).
 */
class AttemptAudits(
    private val home: Path = defaultHome(),
    private val keychainFile: Path = KeychainSecrets.fileOf(System.getenv()),
    private val trail: AuditTrail = AuditTrail(),
    private val networkAudited: (AttemptId) -> NetworkAudit = { NetworkAudit.NOT_AUDITED },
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
    ): DeliveryExecutor =
        trail.fetching(
            executor,
            workflow.config.kinds
                ?.code
                ?.delivery
                ?.pullRequest
                ?.base,
        )

    /**
     * The audit of [attemptId] of [workflow], whose project is the folder of `WORKFLOW.md` and whose workspace key is
     * [key]; [clones] is true when the workflow's workspaces are clones, so `refs/heads/loop/<key>` is a ref Loop alone
     * writes. [record] records an event of the attempt and [saveEvidence] saves the evidence text, returning its
     * reference. [session] is the agent's session of the attempt, which an audit after the last turn stops first.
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
            denyPaths = DenyPaths.of(loopHome, home, keychainFile, deny, denyRead),
            sandboxed = sandboxed,
            trail = trail,
            git = git,
            redactor = redactor,
            record = record,
            saveEvidence = saveEvidence,
            io = io,
            session = session,
            network = { if (sandboxed) networkAudited(attemptId) else NetworkAudit.NOT_AUDITED },
        )
    }

    private companion object {
        fun defaultHome(): Path = Path.of(System.getenv("HOME")?.takeIf { it.isNotBlank() } ?: System.getProperty("user.home"))
    }
}
