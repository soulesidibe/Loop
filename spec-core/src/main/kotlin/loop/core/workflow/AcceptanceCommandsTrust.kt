/*
 * m2-09, m5-00: the commands of an issue's acceptance criteria run on the host with `sh -lc`, so only a tracker whose
 * plugin declares its issue text trusted ([TrackerEntry.issueTextTrust]) may give them. The core reads that
 * declaration, never the tracker's kind name: the `files` tracker declares it, the GitHub tracker only under the rule of
 * `docs/plugins/tracker-github.md`, "Acceptance commands".
 */
package loop.core.workflow

import loop.api.IssueTextTrust
import loop.core.trackers.NamespacedId
import loop.core.trackers.TrackerEntry
import loop.core.trackers.TrackersConfig

/** The start of the sentence of an issue whose tracker's issue text is not trusted. */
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
 * The trust of the issue text of [issueId] as [trackers] declare it: the declaration of the tracker its namespace
 * names, a bare id being the primary tracker's (m4-12). An id whose namespace is not a tracker of the workflow, as after
 * a reload removed it, is untrusted, even when no extra tracker is left: it is never taken as the primary's.
 */
fun issueTextTrustOf(
    trackers: TrackersConfig,
    issueId: String,
): IssueTextTrust = trackers.entry(issueTrackerOf(trackers, issueId))?.issueTextTrust ?: IssueTextTrust.Untrusted(NOT_A_TRACKER)

/**
 * m5-00: the trackers the adapters of the process were built from, [startup], and the tracker id each issue id is read
 * from, [routeOf], as `TrackerPoll.trackerOf` routes it. The adapters keep the settings they were built with, such as
 * GitHub's `trusted_associations`, until a restart, so the issue text an adapter hands over is trusted only as far as its
 * startup entry declares.
 */
class LiveTrackers(
    private val startup: TrackersConfig,
    private val routeOf: (String) -> String,
) {
    /**
     * The trust of the adapter that reads [issueId], whose own tracker id in the workflow in effect is [tracker]: the
     * declaration of its startup entry. An issue read by the adapter of another tracker, as when no adapter has its
     * tracker, is untrusted.
     */
    fun trustOf(
        issueId: String,
        tracker: String,
    ): IssueTextTrust {
        val routed = routeOf(issueId)
        if (routed != tracker) return IssueTextTrust.Untrusted("is read by the adapter of tracker \"$routed\" in loop run, $UNTIL_RESTART")
        return when (val live = startup.entry(routed)?.issueTextTrust) {
            IssueTextTrust.Trusted -> IssueTextTrust.Trusted
            is IssueTextTrust.Untrusted -> IssueTextTrust.Untrusted("${live.reason} since loop run started, $UNTIL_RESTART")
            null -> IssueTextTrust.Untrusted("has no adapter in loop run, $UNTIL_RESTART")
        }
    }

    companion object {
        /** The adapters of a process built from [trackers] itself, such as `loop replay`'s: each id read from its namespace. */
        fun of(trackers: TrackersConfig): LiveTrackers = LiveTrackers(trackers) { issueTrackerOf(trackers, it) }
    }
}

/**
 * Why the commands of the criteria of [issueId] must not run, null when they may (m2-09, m5-00): [blockedReason], why
 * the tracker blocks the issue as read now, says its author is not trusted ([IssueTextTrust.UNTRUSTED_AUTHOR]), or the
 * tracker its namespace names in [trackers], the workflow in effect, is missing or does not declare its issue text
 * trusted, or the adapter of [live] that reads it does not. The `unverified` reason of a verification that refuses them.
 */
fun acceptanceCommandsUntrusted(
    trackers: TrackersConfig,
    issueId: String,
    live: LiveTrackers,
    blockedReason: String? = null,
): String? {
    val untrustedAuthor = blockedReason?.startsWith(IssueTextTrust.UNTRUSTED_AUTHOR) == true
    if (untrustedAuthor) return "$NEEDS_TRUSTED_AUTHOR, and the issue is blocked $blockedReason"
    val tracker = issueTrackerOf(trackers, issueId)
    val declared = issueTextTrustOf(trackers, issueId) as? IssueTextTrust.Untrusted
    if (declared != null) return untrustedSentence(tracker, declared)
    val adapter = live.trustOf(issueId, tracker) as? IssueTextTrust.Untrusted ?: return null
    return untrustedSentence(tracker, adapter)
}

/** The tracker id the namespace of [issueId] names, the primary's for a bare id (m4-12), whether or not [trackers] has it. */
private fun issueTrackerOf(
    trackers: TrackersConfig,
    issueId: String,
): String = NamespacedId.read(issueId, trackers.primary.id).tracker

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
            val untrusted = untrustedTrackersOf(kind, trackers).firstOrNull() ?: return@firstNotNullOfOrNull null
            "kinds.$name.verify.checks[$index] ${untrustedSentence(untrusted.id, untrusted.trust)}"
        }
}

/** A tracker, by its [id], whose issue text gives no command, with the reason in [trust]. */
class UntrustedTracker(
    val id: String,
    val kind: String,
    val trust: IssueTextTrust.Untrusted,
)

/**
 * The trackers [kind] can take an issue from whose issue text is untrusted, in the order written. With one, preflight
 * refuses `acceptance_commands` in the kind ([untrustedAcceptanceCommands]).
 */
fun untrustedTrackersOf(
    kind: KindConfig,
    trackers: TrackersConfig,
): List<UntrustedTracker> =
    takenFrom(kind.match, trackers).mapNotNull { entry ->
        (entry.issueTextTrust as? IssueTextTrust.Untrusted)?.let { UntrustedTracker(entry.id, entry.kind, it) }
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
