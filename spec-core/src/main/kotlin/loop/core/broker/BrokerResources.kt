package loop.core.broker

import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import loop.api.ProjectId
import loop.api.Redactor
import loop.api.ResourceDeclaration
import loop.api.ResourceLock
import loop.api.RunId
import loop.core.events.ResourceQueued
import loop.core.resources.ReadOnlyChecks
import loop.core.resources.ReleaseAnswer
import loop.core.resources.ResourceAnswer
import loop.core.resources.ResourceCommands
import loop.core.resources.ResourceLocks

/**
 * `request_resource` and `release_resource` served by the broker of `loop run` (m5-16), answered inside the turn as
 * since m4-25: the broker takes, queues or marks the lock in the store through [locks] and answers at once, without
 * the request queue. Until m5-16 the tool process did it with the store opened itself. The resources are the grant's,
 * those of the workflow the attempt started with, the ones its tool config snapshot lists; the attempt and the issue
 * are the token's.
 *
 * Every answer is one JSON object, the text the agent reads. `status` is `granted` (with `prepared`, what the
 * provider's prepare returned, and `can` and `cannot`), `preparing` (granted, `loop run` has not prepared it yet),
 * `queued` (with `position` and `reason`) or `released`. A structured failure is a tool error whose `status` is
 * `error`, with an `error` code and a `message`, and the turn goes on: `unknown_resource`, `already_held`,
 * `releasing`, `prepare_failed`, `not_held`, `read_only_check_failed`, or `store` when the store refused the change.
 *
 * `release_resource` first runs the resource's `read_only_check` through [commands] (m4-26), while the resource is
 * still up: since m5-16 in `loop run`, like the check at the end of an attempt, so an agent that reaches the socket
 * without the tool process cannot skip it. A failure is `read_only_check_failed`, with the `difference` and the
 * `restore` entries the agent must run, and the attempt keeps the lock. [live] says whether another project's run is
 * alive (bl-204).
 *
 * Since Loop-160 the releases of one resource by one attempt run one at a time, so a looping agent never runs its
 * check more than once at a time, and a lock is taken or marked only through the attempt's [AttemptGate]: once the
 * attempt ends, a call is the structured failure `ended` and changes nothing.
 */
class BrokerResources(
    private val locks: (RunId) -> ResourceLocks,
    private val live: (ProjectId) -> Boolean,
    private val commands: ResourceCommands,
) {
    /** One answer: its JSON text, and the error code of a structured failure, null otherwise. */
    data class Answer(
        val json: String,
        val error: String? = null,
    )

    /** One `request_resource` of [name] by the attempt of [grant], whose writes go through [gate]. */
    suspend fun request(
        grant: AttemptGrant,
        name: String,
        redactor: Redactor,
        gate: AttemptGate = AttemptGate(),
    ): Answer {
        val words = Words(redactor)
        val resource = declared(grant, name) ?: return words.unknown(grant, name)
        val asked =
            gate.write {
                locks(grant.runId)
                    .ask(grant.projectId, grant.issueId, grant.issueIdentifier, grant.attemptId, resource.kind, resource.id, live)
            } ?: return words.ended(resource)
        val answer = asked.getOrElse { return words.storeFailure(resource, it) }
        return words.answer(resource, answer)
    }

    /**
     * One `release_resource` of [name] by the attempt of [grant], whose writes go through [gate], one at a time per
     * resource (Loop-160).
     */
    suspend fun release(
        grant: AttemptGrant,
        name: String,
        redactor: Redactor,
        gate: AttemptGate = AttemptGate(),
    ): Answer {
        val words = Words(redactor)
        val resource = declared(grant, name) ?: return words.unknown(grant, name)
        return gate.serial("${resource.kind}/${resource.id}").withLock { release(grant, resource, words, gate) }
    }

    private suspend fun release(
        grant: AttemptGrant,
        resource: ResourceDeclaration,
        words: Words,
        gate: AttemptGate,
    ): Answer {
        val locks = locks(grant.runId)
        checkBeforeRelease(grant, locks, resource, words)?.let { return it }
        val released = gate.write { locks.requestRelease(grant.attemptId, resource.kind, resource.id) } ?: return words.ended(resource)
        val answer = released.getOrElse { return words.storeFailure(resource, it) }
        return when (answer) {
            is ReleaseAnswer.Marked ->
                words.reply(
                    STATUS_RELEASED,
                    resource,
                    "Released ${resource.id}. Stop using it now: Loop gives it back and grants it to the next attempt in its queue.",
                )
            is ReleaseAnswer.NotHeld -> {
                val waits =
                    answer.position?.let {
                        " Your request waits at position $it of its queue; Loop drops it when your attempt ends."
                    }
                words.failure(
                    "not_held",
                    resource,
                    "You do not hold ${resource.id}, or you released it already, so there is nothing to release.${waits.orEmpty()}",
                )
            }
        }
    }

    /**
     * The read only check of [resource] before its release (m4-26), when the attempt holds it prepared, so it is up:
     * the failure to answer, which keeps the lock, or null to release it. A lock not held or not prepared yet is left
     * to [ResourceLocks.requestRelease], which answers it.
     */
    private suspend fun checkBeforeRelease(
        grant: AttemptGrant,
        locks: ResourceLocks,
        resource: ResourceDeclaration,
        words: Words,
    ): Answer? {
        val rows = locks.rows().getOrElse { return words.storeFailure(resource, it) }
        val held =
            rows.locks.firstOrNull {
                it.attemptId == grant.attemptId && it.kind == resource.kind && it.resourceId == resource.id && it.releaseRequestedAt == null
            }
        val prepared = held?.prepared ?: return null
        val difference = ReadOnlyChecks.run(resource, prepared, commands) ?: return null
        val restore =
            resource.restore
                .ifEmpty { null }
                ?.joinToString(prefix = " Run the restore entries, in order: ", separator = "; ", postfix = ".")
                .orEmpty()
        return words.failure(
            "read_only_check_failed",
            resource,
            "The read only check of ${resource.id} failed, so you keep it: $difference.$restore " +
                "Then call release_resource again; at the end of your attempt Loop runs the restore entries once itself.",
            "difference" to JsonPrimitive(difference),
            "restore" to JsonArray(resource.restore.map(::JsonPrimitive)),
        )
    }

    private fun declared(
        grant: AttemptGrant,
        name: String,
    ): ResourceDeclaration? = grant.resources.firstOrNull { it.id == name.trim() }

    /** The words of the answers, redacted with the run's redactor. */
    private class Words(
        private val redactor: Redactor,
    ) {
        fun answer(
            resource: ResourceDeclaration,
            answer: ResourceAnswer,
        ): Answer =
            when (answer) {
                is ResourceAnswer.Granted ->
                    reply(
                        STATUS_GRANTED,
                        resource,
                        "Granted ${resource.id}, ready: it is yours until you call release_resource or your attempt ends.",
                        "prepared" to
                            JsonObject(
                                answer.lock.prepared
                                    .orEmpty()
                                    .mapValues { JsonPrimitive(it.value) },
                            ),
                        "can" to JsonArray(resource.can.map(::JsonPrimitive)),
                        "cannot" to JsonArray(resource.cannot.map(::JsonPrimitive)),
                    )
                is ResourceAnswer.Preparing ->
                    reply(
                        STATUS_PREPARING,
                        resource,
                        "Granted, preparing: ${resource.id} is yours and Loop is preparing it. " +
                            "Call request_resource with the same name again in a few seconds to get what you need to use it.",
                    )
                is ResourceAnswer.Queued ->
                    reply(
                        STATUS_QUEUED,
                        resource,
                        "Queued at position ${answer.position}: ${why(answer.reason, resource)}. " +
                            "Call request_resource with the same name again later to check; your place is kept.",
                        "position" to JsonPrimitive(answer.position),
                        "reason" to JsonPrimitive(answer.reason),
                    )
                is ResourceAnswer.AlreadyHeld ->
                    failure(
                        "already_held",
                        resource,
                        "You already hold ${resource.id}, granted with ${describe(answer.lock)}. " +
                            "Use it, and call release_resource when you are done.",
                    )
                is ResourceAnswer.Releasing ->
                    failure(
                        "releasing",
                        resource,
                        "You released ${resource.id} and Loop is giving it back. Request it again once that is done.",
                    )
                is ResourceAnswer.PrepareFailed ->
                    failure(
                        "prepare_failed",
                        resource,
                        "Loop could not prepare ${resource.id}: ${answer.lock.prepareError}. It is released; request it again to retry.",
                    )
            }

        /** Why a request waits (m4-26), by the `reason` of `resource_queued`. */
        private fun why(
            reason: String,
            resource: ResourceDeclaration,
        ): String =
            when (reason) {
                ResourceQueued.LIMIT ->
                    "the machine already holds as many resources of this kind as its limit allows. " +
                        "If you hold one of them and do not need both at once, release it with release_resource, " +
                        "or two attempts may each wait for the other"
                ResourceQueued.DIRTY -> "the read only check of ${resource.id} failed, Loop lends it again once a check passes"
                else -> "another attempt holds ${resource.id}"
            }

        private fun describe(lock: ResourceLock): String =
            lock.prepared
                .orEmpty()
                .entries
                .joinToString(", ") { "${it.key} ${it.value}" }
                .ifEmpty { "nothing to use it" }

        fun unknown(
            grant: AttemptGrant,
            name: String,
        ): Answer =
            failure(
                "unknown_resource",
                null,
                "\"${name.take(NAME_MAX)}\" is not a resource of the workflow. " +
                    "The resources are: ${grant.resources.joinToString(", ") { it.id }}.",
            )

        fun storeFailure(
            resource: ResourceDeclaration,
            error: Throwable,
        ): Answer {
            val reason = (error.message ?: error::class.simpleName ?: "unknown error").trimEnd('.')
            return failure(STORE_ERROR, resource, "The store refused the change: $reason. Nothing changed; call again.")
        }

        /** A call that came once the attempt ended (Loop-160). */
        fun ended(resource: ResourceDeclaration): Answer =
            failure("ended", resource, "Your attempt ended, so Loop takes or gives back no resource for it. Nothing changed.")

        fun reply(
            status: String,
            resource: ResourceDeclaration,
            message: String,
            vararg fields: Pair<String, JsonElement>,
        ): Answer = Answer(json(status, resource, message, *fields))

        fun failure(
            code: String,
            resource: ResourceDeclaration?,
            message: String,
            vararg fields: Pair<String, JsonElement>,
        ): Answer = Answer(json(STATUS_ERROR, resource, message, "error" to JsonPrimitive(code), *fields), error = code)

        private fun json(
            status: String,
            resource: ResourceDeclaration?,
            message: String,
            vararg fields: Pair<String, JsonElement>,
        ): String {
            val ids = resource?.let { listOf("resource" to JsonPrimitive(it.id), "kind" to JsonPrimitive(it.kind)) }.orEmpty()
            val all = listOf("status" to JsonPrimitive(status)) + ids + fields + ("message" to JsonPrimitive(message))
            return redactor.redact(JsonObject(all.toMap()).toString())
        }
    }

    companion object {
        const val STATUS_GRANTED = "granted"
        const val STATUS_PREPARING = "preparing"
        const val STATUS_QUEUED = "queued"
        const val STATUS_RELEASED = "released"
        const val STATUS_ERROR = "error"

        /** The error code of a store that refused the change, a transient failure. */
        const val STORE_ERROR = "store"

        /** The longest name an `unknown_resource` answer quotes. */
        private const val NAME_MAX = 128
    }
}
