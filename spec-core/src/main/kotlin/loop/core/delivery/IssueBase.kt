package loop.core.delivery

import loop.api.Issue
import loop.core.workflow.WorkflowFile

/**
 * The base branch of an issue (Loop-221, ADR 0004): the branch `delivery.pull_request.milestone_bases` maps its
 * milestone to, else `delivery.pull_request.base`. Its workspace starts from it, its pull request targets it and its
 * merge check merges and lands on it. Read from the `code` kind, whose delivery the host builds.
 */
object IssueBase {
    /** The base of [issue] under [workflow], null when the workflow delivers no pull request. */
    fun of(
        workflow: WorkflowFile,
        issue: Issue,
    ): String? {
        val pullRequest =
            workflow.config.kinds
                ?.code
                ?.delivery
                ?.pullRequest ?: return null
        return issue.milestone?.let { pullRequest.milestoneBases[it] } ?: pullRequest.base
    }

    /** True when [base] is a branch of `milestone_bases` and not the default base, the one a release branch issue has. */
    fun mapped(
        workflow: WorkflowFile,
        base: String,
    ): Boolean {
        val pullRequest =
            workflow.config.kinds
                ?.code
                ?.delivery
                ?.pullRequest ?: return false
        return base != pullRequest.base && base in pullRequest.milestoneBases.values
    }

    /** Why a candidate whose milestone maps a release branch the remote does not have is not dispatched. */
    const val MISSING: String = "base_missing"

    /** Why a candidate whose release branch could not be read is not dispatched this tick. */
    const val UNREADABLE: String = "base_unreadable"

    /** Why an issue whose pull request targets a base it no longer resolves to is parked. */
    const val CHANGED: String = "base_changed"

    /** The `candidate_skipped` reasons of a base, which `loop status` shows while the live run skips the issue. */
    val SKIP_REASONS: Set<String> = setOf(MISSING, UNREADABLE)
}

/**
 * Loop-221: this workflow as one issue sees it, every kind's `delivery.pull_request.base` set to [base], the issue's
 * base, so every reader of the base, the delivery built from the workflow included, reads the issue's. This workflow
 * itself when [base] is null, already the code kind's base, or the workflow delivers no pull request. The source hash
 * stays, so the config version an attempt records does not change.
 */
fun WorkflowFile.withBase(base: String?): WorkflowFile {
    val kinds = config.kinds ?: return this
    val current =
        kinds.code.delivery.pullRequest
            ?.base ?: return this
    if (base == null || base == current) return this
    val named =
        kinds.named.mapValues { (_, kind) ->
            val pullRequest = kind.delivery.pullRequest ?: return@mapValues kind
            kind.copy(delivery = kind.delivery.copy(pullRequest = pullRequest.copy(base = base)))
        }
    return copy(config = config.copy(kinds = kinds.copy(named = named)))
}
