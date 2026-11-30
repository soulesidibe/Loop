package loop.core.workflow

import loop.core.trackers.TrackerEntry
import loop.core.trackers.TrackersConfig

/**
 * The check of `delivery.on_delivered.move_to` (m2-26, every kind since m4-18, every tracker since bl-266): a delivered
 * issue leaves its tracker's work for good, so the state it moves to must be a terminal state of the issue's own
 * tracker. A kind whose `match` names a tracker can match that tracker only; any other kind, the default kind or one
 * matched by label or state, can match every tracker of the workflow.
 *
 * - A string is checked against every tracker the kind can match.
 * - A map of tracker id to state names only trackers of the workflow, each entry is a terminal state of the tracker it
 *   names, and every tracker the kind can match has an entry.
 *
 * The refusal of a string names the tracker only when the trackers of the workflow differ in their terminal states;
 * otherwise, one tracker included, it keeps the m2-26 message, true of every tracker.
 */
internal object OnDeliveredCheck {
    /** The first refusal of the kinds of [kinds] against [trackers], null when every `move_to` passes. */
    fun refusal(
        kinds: KindsConfig?,
        trackers: TrackersConfig,
    ): String? =
        kinds?.named?.firstNotNullOfOrNull { (name, kind) ->
            refusal("kinds.$name.delivery.on_delivered.move_to", kind, trackers)
        }

    private fun refusal(
        key: String,
        kind: KindConfig,
        trackers: TrackersConfig,
    ): String? {
        val delivery = kind.delivery
        val matchable = kind.match.tracker?.let { id -> trackers.all.filter { it.id == id } } ?: trackers.all
        val sameTerminals = trackers.all.mapTo(mutableSetOf()) { it.terminalSet() }.size == 1
        delivery.onDeliveredMoveTo?.let { state ->
            return matchable.firstOrNull { !it.isTerminal(state) }?.let { tracker ->
                notTerminal(key, state, tracker, named = !sameTerminals)
            }
        }
        val byTracker = delivery.onDeliveredMoveToByTracker
        if (byTracker.isEmpty()) return null
        byTracker.keys.firstOrNull { trackers.entry(it) == null }?.let { id ->
            return "$key.$id names no tracker of this workflow, use one of ${trackers.ids.joinToString(", ")}"
        }
        byTracker.forEach { (id, state) ->
            val tracker = checkNotNull(trackers.entry(id))
            if (!tracker.isTerminal(state)) return notTerminal("$key.$id", state, tracker, named = true)
        }
        return matchable.firstOrNull { it.id !in byTracker }?.let { tracker ->
            "$key has no state for the ${tracker.id} tracker, which the kind can match, use one of ${tracker.terminals()}"
        }
    }

    private fun notTerminal(
        key: String,
        state: String,
        tracker: TrackerEntry,
        named: Boolean,
    ): String {
        val of = if (named) " of the ${tracker.id} tracker" else ""
        return "$key is \"$state\", which is not a terminal state$of, use one of ${tracker.terminals()}"
    }

    private fun TrackerEntry.terminals(): String = terminalStates.joinToString(", ")

    /** The terminal states, compared trimmed and lowercase like every state. */
    private fun TrackerEntry.terminalSet(): Set<String> = terminalStates.map { it.trim().lowercase() }.toSet()
}
