package loop.core.merge

import loop.api.DeliveryExecutor
import loop.core.audit.AuditReport
import loop.core.events.EventDefinition
import loop.core.workflow.WorkflowFile

/**
 * The remote part of the audit, which the merge check runs again just before the merge (m5-29), given by the
 * orchestrator (`AttemptAudits.beforeMerge`). None by default: the merge goes on as before.
 */
internal fun interface MergeAudit {
    /**
     * Audits the commits of [head], the merged head of the issue [issueId] in the workspace of [key], and its pull
     * request [number] through [executor], recording through [record]. Null when [executor] reads no ancestry, a failure
     * when a read failed or could not judge everything, permanent unless a GitHub read may pass with time, else the report.
     */
    suspend fun run(
        workflow: WorkflowFile,
        executor: DeliveryExecutor,
        issueId: String,
        key: String,
        head: String,
        number: Long,
        record: suspend (EventDefinition, Map<String, String>) -> Unit,
    ): Result<AuditReport>?

    companion object {
        val NONE = MergeAudit { _, _, _, _, _, _, _ -> null }
    }
}
