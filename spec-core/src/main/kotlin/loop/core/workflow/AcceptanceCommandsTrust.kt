package loop.core.workflow

import loop.api.IssueTextTrust
import loop.core.trackers.NamespacedId
import loop.core.trackers.TrackerEntry
import loop.core.trackers.TrackersConfig

/**
 * m2-09, m5-00: the commands of an issue's acceptance criteria run on the host with `sh -lc`, so only a tracker whose
 * plugin declares its issue text trusted ([TrackerEntry.issueTextTrust]) may give them. The core reads that
 * declaration, never the tracker's kind name: the `files` tracker declares it, the GitHub tracker only under the rule of
 * `docs/plugins/tracker-github.md`, "Acceptance commands".
 */
private const val NEEDS_TRUSTED_TRACKER = "acceptance_commands needs a tracker whose issue text is trusted"

/** The reason of an issue id whose tracker part names no tracker of the workflow. */
private const val NOT_A_TRACKER = "is not a tracker of the workflow"

/** The end of the reason of a reloaded tracker that loop run does not trust as it runs (m5-00). */
private const val UNTIL_RESTART = "restart loop run to trust its issue text"

/** The start of the reason of a blocked issue whose tracker does not trust its author, such as GitHub's (bl-157). */
private const val NEEDS_TRUSTED_AUTHOR = "acceptance_commands needs an issue by a trusted author"

/**
 * The reason a verification outside an attempt refuses the commands of an issue no dispatch froze a list for (m5-00):
 * a restored wait, the merge check or `loop replay --verify` never freezes, so they never run a list nobody vetted.
 */
const val NO_FROZEN_LIST: String =
    "no acceptance command list was frozen at a dispatch of the issue, so its commands do not run outside an attempt"

/**
 * The trust of the issue text of [issueId], its own tracker's declaration, the tracker [TrackersConfig.trackerOf] finds
 * like every other read of the core: a bare id is the primary tracker's (m4-12), and with no extra tracker every id is.
 * An id that names a tracker the workflow does not have, as after a reload removed it, is untrusted, never taken as the
 * primary's.
 */
fun issueTextTrustOf(
    trackers: TrackersConfig,
    issueId: String,
): IssueTextTrust = trackers.trackerOf(issueId)?.issueTextTrust ?: IssueTextTrust.Untrusted(NOT_A_TRACKER)

/**
 * Why the commands of the criteria of [issueId] must not run, null when they may (m2-09, m5-00): its tracker's issue
 * text is not trusted, or [blockedReason], why the tracker blocks the issue as read now, says its author is not trusted
 * ([IssueTextTrust.UNTRUSTED_AUTHOR]). The `unverified` reason of a verification that refuses them.
 */
fun acceptanceCommandsUntrusted(
    trackers: TrackersConfig,
    issueId: String,
    blockedReason: String? = null,
): String? {
    val untrustedAuthor = blockedReason?.startsWith(IssueTextTrust.UNTRUSTED_AUTHOR) == true
    if (untrustedAuthor) return "$NEEDS_TRUSTED_AUTHOR, and the issue is blocked $blockedReason"
    val trust = issueTextTrustOf(trackers, issueId) as? IssueTextTrust.Untrusted ?: return null
    val tracker = trackers.trackerOf(issueId)?.id ?: NamespacedId.read(issueId, trackers.primary.id).tracker
    return untrustedSentence(tracker, trust)
}

/**
 * m5-00: this reloaded workflow with the trust of each tracker bound by [startup], the trackers `loop run` built its
 * adapters from. The adapters are built once per run and keep the settings they started with, such as GitHub's
 * `trusted_associations`, so a tracker is trusted only when the reloaded file and the startup tracker of the same id
 * both declare it. A tracker id that was not there at startup is untrusted until a restart.
 */
fun WorkflowFile.withIssueTextTrustBoundBy(startup: TrackersConfig): WorkflowFile {
    fun bound(entry: TrackerEntry): IssueTextTrust {
        if (entry.issueTextTrust != IssueTextTrust.Trusted) return entry.issueTextTrust
        return when (val live = startup.entry(entry.id)?.issueTextTrust) {
            IssueTextTrust.Trusted -> IssueTextTrust.Trusted
            is IssueTextTrust.Untrusted -> IssueTextTrust.Untrusted("${live.reason} since loop run started, $UNTIL_RESTART")
            null -> IssueTextTrust.Untrusted("was not a tracker when loop run started, $UNTIL_RESTART")
        }
    }
    return copy(
        trackerIssueTextTrust = bound(trackers.primary),
        extraTrackers = extraTrackers.map { it.copy(issueTextTrust = bound(it)) },
    )
}

/**
 * The `invalid_config` message of the first kind that declares `acceptance_commands` and can take an issue of a tracker
 * whose issue text is untrusted, null when the workflow has none; preflight fails with it (m2-09, m5-00).
 */
fun untrustedAcceptanceCommands(workflow: WorkflowFile): String? {
    val trackers = workflow.trackers
    // m4-18: every kind, in the order written, each for every tracker its match lets it take issues from.
    return workflow.config.kinds
        ?.named
        .orEmpty()
        .firstNotNullOfOrNull { (name, kind) ->
            val index =
                kind.checks.indexOfFirst { it is CheckConfig.AcceptanceCommands }.takeIf { it >= 0 } ?: return@firstNotNullOfOrNull null
            takenFrom(kind.match, trackers).firstNotNullOfOrNull { entry ->
                val trust = entry.issueTextTrust as? IssueTextTrust.Untrusted ?: return@firstNotNullOfOrNull null
                "kinds.$name.verify.checks[$index] ${untrustedSentence(entry.id, trust)}"
            }
        }
}

/**
 * The trackers a kind of [match] can take issues from (m4-18): the one its `tracker` names, else every tracker. The
 * default kind takes the issues no other kind matches, of any tracker.
 */
private fun takenFrom(
    match: KindMatch,
    trackers: TrackersConfig,
): List<TrackerEntry> {
    val only = match.tracker?.takeUnless { match.default } ?: return trackers.all
    return listOfNotNull(trackers.entry(only))
}

private fun untrustedSentence(
    tracker: String,
    trust: IssueTextTrust.Untrusted,
): String = "$NEEDS_TRUSTED_TRACKER, and tracker \"$tracker\" ${trust.reason}"
