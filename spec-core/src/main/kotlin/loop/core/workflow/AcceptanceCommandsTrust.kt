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

/**
 * The trust of the issue text of [issueId], its own tracker's declaration. A bare id is the primary tracker's (m4-12);
 * an id that names a tracker the workflow does not have, as after a reload removed it, is untrusted, never taken as the
 * primary's.
 */
fun issueTextTrustOf(
    trackers: TrackersConfig,
    issueId: String,
): IssueTextTrust {
    val tracker = NamespacedId.read(issueId, trackers.primary.id).tracker
    return trackers.entry(tracker)?.issueTextTrust ?: IssueTextTrust.Untrusted(NOT_A_TRACKER)
}

/**
 * Why the commands of the criteria of [issueId] must not run, null when its tracker's issue text is trusted: the
 * `unverified` reason of a verification that refuses them (m2-09).
 */
fun acceptanceCommandsUntrusted(
    trackers: TrackersConfig,
    issueId: String,
): String? {
    val trust = issueTextTrustOf(trackers, issueId) as? IssueTextTrust.Untrusted ?: return null
    return untrustedSentence(NamespacedId.read(issueId, trackers.primary.id).tracker, trust)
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
