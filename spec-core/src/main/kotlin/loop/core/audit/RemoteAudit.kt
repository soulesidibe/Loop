package loop.core.audit

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import loop.api.DeliveryExecutor
import loop.api.PullRequest
import loop.api.PullRequestState
import loop.api.RecordedEvent
import loop.core.delivery.MergeCheck
import loop.core.events.AuditViolation
import loop.core.events.BranchPushed
import loop.core.events.Delivery
import loop.core.events.PullRequestMerged
import loop.core.events.PullRequestOpened
import loop.core.events.PullRequestUpdated
import loop.core.verify.WorkspaceGit
import java.io.IOException
import java.nio.file.Path
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.cancellation.CancellationException

/**
 * The remote part of the audit (m5-29, story 159, PLAN 11.2 layer 4). It reads GitHub only through [executor], the pull
 * request delivery of the issue, whose branch is [branch] and whose base is [base]:
 *
 * - **Ancestry.** No commit made in the workspace may be reachable from [base] or a release branch on GitHub (a branch
 *   under `release/`), unless Loop merged it. It tests ancestry, not who pushed, since pull requests the operator merges
 *   during a run are normal.
 *   The commits made in the workspace are those of `git rev-list` from its head, without the commits the project's
 *   `refs/loop/base/<base>`, `refs/loop/workspace/<key>` and `refs/loop/workspace-base/<key>` reach, nor those of the
 *   heads Loop merged in this run. Only the roots of that set are read, at most [MAX_ROOTS], since a commit reachable
 *   from a branch makes a root reachable too.
 * - **Pull request.** The pull request Loop delivered in this run ([Delivered]) is read by its number: its head must be
 *   the commit Loop last pushed to [branch], its state the one Loop left, open or merged by Loop. With no pull request
 *   Loop delivered in this run, after a restart for example, the pull request of [branch] found is evidence only and the
 *   remote part incomplete; so is a pull request whose head GitHub does not show, or with no push of Loop's on record.
 *
 * A delivery that reads no ancestry ([DeliveryExecutor.readsAncestry] false), no [base], a base Loop never fetched in the
 * project, a git failure ([Read.local]) or a GitHub read that fails, the base tip read first included, leaves the remote
 * part not audited ([Read.audited] false), never passed; a violation found before a failed read is kept.
 */
class RemoteAudit(
    private val executor: DeliveryExecutor,
    private val base: String?,
    private val branch: String,
    private val git: WorkspaceGit,
    private val io: CoroutineContext = Dispatchers.IO,
) {
    /**
     * What Loop did on GitHub for the issue in this run: the heads it [merged], the [number] of the pull request it
     * opened, updated or merged last, null when none, the [head] it last pushed to the branch, null when none, and the
     * [state] it left that pull request in.
     */
    data class Delivered(
        val merged: Set<String>,
        val number: Long?,
        val head: String?,
        val state: PullRequestState,
    ) {
        companion object {
            /** What Loop's delivery events of the issue ([AuditTrail.delivered]) say it did on [branch]. */
            fun of(
                events: List<RecordedEvent>,
                branch: String,
            ): Delivered {
                val merges = events.filter { it.kind == PullRequestMerged.name }
                val number =
                    events
                        .lastOrNull { it.kind in NUMBERED }
                        ?.data
                        ?.get(Delivery.NUMBER)
                        ?.toLongOrNull()
                val head =
                    events
                        .lastOrNull { it.kind == BranchPushed.name && it.data[Delivery.BRANCH] == branch }
                        ?.data
                        ?.get(Delivery.SHA)
                val mergedIt = number != null && merges.any { it.data[Delivery.NUMBER]?.toLongOrNull() == number }
                return Delivered(
                    merged = merges.mapNotNull { it.data[Delivery.SHA]?.lowercase() }.toSet(),
                    number = number,
                    head = head,
                    state = if (mergedIt) PullRequestState.Merged else PullRequestState.Open,
                )
            }

            private val NUMBERED = setOf(PullRequestOpened.name, PullRequestUpdated.name, PullRequestMerged.name)
        }
    }

    /**
     * What one remote audit read: its [findings], whether every read succeeded ([audited]), what it could not judge
     * ([gaps], so [incomplete]: more roots than [MAX_ROOTS], a pull request with no record of Loop's to judge it against,
     * a head GitHub does not show) and the [failure] that left it not audited, [local] when that failure is a read of the
     * project's git, not of GitHub.
     */
    class Read(
        val findings: List<AuditFinding>,
        val audited: Boolean,
        val gaps: List<String> = emptyList(),
        val failure: Throwable? = null,
        val local: Boolean = false,
    ) {
        val incomplete: Boolean get() = gaps.isNotEmpty()
    }

    /**
     * Audits the commits of [head] in the repository of [root], the workspace or the project, whose project is [project]
     * and whose workspace key is [key], and the pull request against what Loop [delivered]. The tip of [base] on GitHub
     * is read before the compares, so a base gone there fails the read instead of reading every commit as not reachable.
     */
    suspend fun run(
        project: Path,
        key: String,
        root: Path,
        head: String,
        delivered: Delivered,
    ): Read {
        if (!executor.readsAncestry) return Read(emptyList(), audited = false, failure = IOException(NO_ANCESTRY))
        val base = base ?: return Read(emptyList(), audited = false, failure = IOException("the delivery has no base branch"))
        val findings = mutableListOf<AuditFinding>()
        val gaps = mutableListOf<String>()
        val failed: (Throwable) -> Read = { error -> Read(findings.toList(), audited = false, failure = error) }
        val roots = read { Result.success(withContext(io) { roots(project, key, root, head, base, delivered.merged) }) }
        val commits = roots.getOrElse { return Read(emptyList(), audited = false, failure = it, local = true) }
        if (commits.isNotEmpty()) {
            read { executor.baseTip() }.getOrElse { return failed(it) }
            val branches = listOf(base) + read { executor.releaseBranches() }.getOrElse { return failed(it) }.filter { it != base }
            for (commit in commits.take(MAX_ROOTS)) {
                for (branch in branches) {
                    val reachable = read { executor.reachable(commit, branch) }.getOrElse { return failed(it) }
                    if (reachable) findings += AuditFinding(AuditViolation.REMOTE, commit, reachedDetail(branch), violation = true)
                }
            }
            if (commits.size > MAX_ROOTS) gaps += "${commits.size} roots of the workspace's commits, the first $MAX_ROOTS read"
        }
        findings += pullRequest(delivered, gaps).getOrElse { return failed(it) }
        return Read(findings.toList(), audited = true, gaps = gaps.toList())
    }

    /**
     * The findings of the pull request against what Loop [delivered]; what it could not judge goes to [gaps]: a pull
     * request Loop did not deliver in this run, a head GitHub does not show, or no push of Loop's on record.
     */
    private suspend fun pullRequest(
        delivered: Delivered,
        gaps: MutableList<String>,
    ): Result<List<AuditFinding>> {
        val number = delivered.number
        if (number == null) {
            val found = read { executor.findPullRequest(branch) }.getOrElse { return Result.failure(it) }
            if (found != null) gaps += "pull request #${found.number} of $branch, which Loop did not deliver in this run"
            return Result.success(listOfNotNull(found?.let(::unknown)))
        }
        val pull = read { executor.pullRequest(number) }.getOrElse { return Result.failure(it) }
        val subject = "#$number"
        val findings = mutableListOf<AuditFinding>()
        if (pull.state != delivered.state) {
            val detail = "the pull request is ${pull.state.word()} on GitHub, Loop left it ${delivered.state.word()}"
            findings += AuditFinding(AuditViolation.PULL_REQUEST, subject, detail, violation = true)
        }
        val shown = pull.headSha
        val pushed = delivered.head
        when {
            shown == null -> gaps += "the head of $subject, which GitHub does not show"
            pushed == null -> gaps += "the head of $subject, with no push of Loop to $branch on record"
            !shown.equals(pushed, ignoreCase = true) -> {
                val detail = "its head on GitHub is $shown, Loop last pushed $pushed to $branch"
                findings += AuditFinding(AuditViolation.PULL_REQUEST, subject, detail, violation = true)
            }
        }
        return Result.success(findings)
    }

    /** The evidence of a pull request of [branch] Loop did not deliver in this run, so nothing to judge it against. */
    private fun unknown(pull: PullRequest): AuditFinding {
        val detail =
            "the pull request of $branch is ${pull.state.word()} at ${pull.headSha ?: "an unknown head"}, " +
                "Loop did not open, update or merge it in this run"
        return AuditFinding(AuditViolation.PULL_REQUEST, "#${pull.number}", detail, violation = false)
    }

    /**
     * The roots of the commits made in the workspace: those [head] reaches in [root] and none of Loop's own refs of the
     * project, nor the [merged] heads, reach. Fails when the base was never fetched in the project, since every commit
     * of the history would then be read as made in the workspace.
     */
    private fun roots(
        project: Path,
        key: String,
        root: Path,
        head: String,
        base: String,
        merged: Set<String>,
    ): List<String> {
        val baseRef = MergeCheck.baseRef(base)
        val baseSha = resolve(project, baseRef) ?: throw IOException("$baseRef is not in the project, Loop never fetched the base")
        val starts =
            listOf(AttemptAudit.WORKSPACE_PREFIX + key, AttemptAudit.WORKSPACE_BASE_PREFIX + key).mapNotNull { resolve(project, it) }
        val known = (listOf(baseSha) + starts + merged).distinct().filter { git.hasCommit(root, it) }
        val outcome = git.run(root, "rev-list", "--parents", head, "--not", *known.toTypedArray(), "--")
        if (outcome.code != 0) throw IOException("git rev-list failed in $root: ${outcome.firstLine()}")
        val lines =
            outcome.stdout
                .lineSequence()
                .map { it.trim().split(' ') }
                .filter { it.first().isNotEmpty() }
                .toList()
        val made = lines.map { it.first() }.toSet()
        return lines.filter { line -> line.drop(1).none { it in made } }.map { it.first() }
    }

    /** The commit [ref] names in [project], null when there is none. */
    private fun resolve(
        project: Path,
        ref: String,
    ): String? {
        val outcome = git.run(project, "rev-parse", "--verify", "--quiet", "$ref^{commit}")
        return outcome.stdout.trim().takeIf { outcome.code == 0 && it.isNotEmpty() }
    }

    /** The result of a read, an exception it throws turned into its failure. */
    private suspend fun <T> read(block: suspend () -> Result<T>): Result<T> =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }

    private fun reachedDetail(branch: String): String = "reachable from $branch on GitHub, and Loop did not merge it"

    private fun PullRequestState.word(): String = name.lowercase()

    companion object {
        /** At most this many roots of the workspace's commits are read; past it the remote part is incomplete. */
        const val MAX_ROOTS = 20

        const val NO_ANCESTRY = "the delivery cannot read the ancestry of a commit on its provider"
    }
}
