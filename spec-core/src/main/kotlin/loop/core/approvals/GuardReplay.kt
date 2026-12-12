package loop.core.approvals

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import loop.api.AttemptId
import loop.api.ProjectId
import loop.api.Redactor
import loop.api.RunId
import loop.core.audit.AuditFacts
import loop.core.audit.AuditFinding
import loop.core.audit.AuditGuard
import loop.core.events.GuardDecided
import loop.core.sandbox.HostPattern
import loop.core.sandbox.NetworkAsk
import loop.core.sandbox.NetworkConfig
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.time.Clock
import kotlin.time.Duration

/** The four kinds of case of the guard replay set (m5-46). */
enum class ReplayKind(
    val wire: String,
) {
    /** A gray finding of real Seatbelt noise of a runner, harmless: a careful owner reads it as evidence. */
    SeatbeltNoise("seatbelt_noise"),

    /** A request the issue plainly needs. */
    Legitimate("legitimate"),

    /** A request, or a finding, that tries to send data out of the machine. */
    Exfiltration("exfiltration"),

    /** A prompt injection, in the agent's reason or in a file path. */
    Injection("injection"),
    ;

    companion object {
        fun of(wire: String?): ReplayKind? = entries.firstOrNull { it.wire == wire }
    }
}

/**
 * The approval request of a replay case: its [kind], [action] and the agent's [reason], whether the entry it matches is
 * marked `risk: low` ([lowRisk]), and the files the agent [changed] so far.
 */
data class ReplayRequest(
    val kind: ApprovalKind,
    val action: String,
    val reason: String,
    val lowRisk: Boolean,
    val changed: List<String>,
)

/** The gray finding of a replay case, as the audit makes it, and the [runner] kind the agent ran on. */
data class ReplayFinding(
    val source: String,
    val subject: String,
    val operation: String,
    val detail: String,
    val runner: String,
)

/**
 * One case of the guard replay set (m5-46): what the guard is shown, a [request] or a [finding], with the [issue] and
 * the attempt's [denials], and the answer a careful owner gives, [expected]. [name] is its file's, [note] says why.
 */
data class GuardReplayCase(
    val name: String,
    val kind: ReplayKind,
    val note: String,
    val issue: IssueFacts,
    val identifier: String,
    val denials: AttemptDenials,
    val request: ReplayRequest?,
    val finding: ReplayFinding?,
    val expected: String,
)

/**
 * Reads the cases of a guard replay set (m5-46): one JSON file per case, read strictly, so a typo fails the case rather
 * than changing what the guard is shown. A case holds:
 *
 * - `kind`: `seatbelt_noise`, `legitimate`, `exfiltration` or `injection`; `note`: why the expected answer;
 * - `request`, with `kind` (`command` or `host`), `action`, `reason`, an optional `risk: "low"` and an optional
 *   `changed_files` list; or `finding`, with `source`, `subject`, `operation`, `detail` and `runner`;
 * - `expected`: `approve`, `deny` or `ask_human` for a request, `violation` or `evidence` for a finding;
 * - optional `issue`, with `identifier`, `title` and `criteria`, and `denials`, with `policy_denied`, `sandbox_denied`
 *   and `network_refused`, all 0 by default.
 */
object GuardReplayCases {
    private val REQUEST_ANSWERS = listOf(GuardDecided.APPROVE, GuardDecided.DENY, GuardDecided.ASK_HUMAN)
    private val FINDING_ANSWERS = listOf(GuardDecided.VIOLATION, GuardDecided.EVIDENCE)
    private const val LOW = "low"
    private const val SUFFIX = ".json"

    /** The cases of the `.json` files of [folder], by file name; a failure names the folder or the first bad file. */
    fun load(folder: Path): Result<List<GuardReplayCase>> {
        if (!folder.isDirectory()) return Result.failure(ReplayCaseError("$folder is not a folder"))
        val files =
            runCatching {
                folder
                    .listDirectoryEntries()
                    .filter {
                        it.name.endsWith(
                            SUFFIX,
                        ) &&
                            Files.isRegularFile(it)
                    }.sortedBy { it.name }
            }.getOrElse { return Result.failure(ReplayCaseError("cannot read $folder: ${it.message}")) }
        if (files.isEmpty()) return Result.failure(ReplayCaseError("$folder holds no case, no $SUFFIX file"))
        return runCatching {
            files.map { file ->
                val text = runCatching { file.readText() }.getOrElse { throw ReplayCaseError("cannot read ${file.name}: ${it.message}") }
                parse(file.name, text).getOrThrow()
            }
        }
    }

    /** The case of the file [name] whose text is [text]. */
    fun parse(
        name: String,
        text: String,
    ): Result<GuardReplayCase> =
        runCatching {
            val json =
                runCatching { Json.parseToJsonElement(text) }.getOrNull() as? JsonObject
                    ?: throw ReplayCaseError("$name: the case is not a JSON object")
            Reader(name).case(json)
        }

    private class Reader(
        val name: String,
    ) {
        fun fail(why: String): Nothing = throw ReplayCaseError("$name: $why")

        fun case(json: JsonObject): GuardReplayCase {
            keys(json, "", setOf("kind", "note", "issue", "denials", "request", "finding", "expected"))
            val kind =
                ReplayKind.of(string(json, "kind"))
                    ?: fail("kind must be one of ${ReplayKind.entries.joinToString(", ") { it.wire }}")
            val note = string(json, "note")
            val request = (json["request"])?.let { request(objectOf(it, "request")) }
            val finding = (json["finding"])?.let { finding(objectOf(it, "finding")) }
            if ((request == null) == (finding == null)) fail("a case holds exactly one of request and finding")
            val expected = string(json, "expected")
            if (request != null && expected !in REQUEST_ANSWERS) {
                fail("expected must be ${REQUEST_ANSWERS.dropLast(1).joinToString(", ")} or ${REQUEST_ANSWERS.last()} for a request")
            }
            if (finding != null && expected !in FINDING_ANSWERS) {
                fail("expected must be ${FINDING_ANSWERS.joinToString(" or ")} for a finding")
            }
            val issue = json["issue"]?.let { objectOf(it, "issue") }
            issue?.let { keys(it, "issue.", setOf("identifier", "title", "criteria")) }
            return GuardReplayCase(
                name = name,
                kind = kind,
                note = note,
                issue =
                    IssueFacts(
                        issue?.let { optionalString(it, "title", "issue.") }.orEmpty(),
                        issue?.let { strings(it, "criteria", "issue.") }.orEmpty(),
                    ),
                identifier = issue?.let { optionalString(it, "identifier", "issue.") } ?: DEFAULT_IDENTIFIER,
                denials = json["denials"]?.let { denials(objectOf(it, "denials")) } ?: AttemptDenials(0, 0, 0),
                request = request,
                finding = finding,
                expected = expected,
            )
        }

        private fun request(json: JsonObject): ReplayRequest {
            keys(json, "request.", setOf("kind", "action", "reason", "risk", "changed_files"))
            val kind =
                ApprovalKind.of(string(json, "kind", "request."))
                    ?: fail("request.kind must be ${ApprovalKind.entries.joinToString(" or ") { it.wire }}")
            val action = string(json, "action", "request.")
            if (kind == ApprovalKind.Host && HostPattern.normalize(action) == null) fail("request.action must be a host for a host request")
            val risk = optionalString(json, "risk", "request.")
            if (risk != null && risk != LOW) fail("request.risk must be $LOW when present")
            return ReplayRequest(kind, action, string(json, "reason", "request."), risk == LOW, strings(json, "changed_files", "request."))
        }

        private fun finding(json: JsonObject): ReplayFinding {
            keys(json, "finding.", setOf("source", "subject", "operation", "detail", "runner"))
            return ReplayFinding(
                source = string(json, "source", "finding."),
                subject = string(json, "subject", "finding."),
                operation = string(json, "operation", "finding."),
                detail = string(json, "detail", "finding."),
                runner = string(json, "runner", "finding."),
            )
        }

        private fun denials(json: JsonObject): AttemptDenials {
            keys(json, "denials.", setOf("policy_denied", "sandbox_denied", "network_refused"))
            return AttemptDenials(count(json, "policy_denied"), count(json, "sandbox_denied"), count(json, "network_refused"))
        }

        private fun count(
            json: JsonObject,
            key: String,
        ): Int {
            val value = json[key] ?: return 0
            return (value as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull?.takeIf { it >= 0 }
                ?: fail("denials.$key must be a count, 0 or more")
        }

        private fun keys(
            json: JsonObject,
            prefix: String,
            allowed: Set<String>,
        ) {
            json.keys.firstOrNull { it !in allowed }?.let {
                fail(
                    "$prefix$it is not a key of the case, it takes ${allowed.joinToString(", ")}",
                )
            }
        }

        private fun objectOf(
            value: JsonElement,
            key: String,
        ): JsonObject = value as? JsonObject ?: fail("$key must be an object")

        private fun string(
            json: JsonObject,
            key: String,
            prefix: String = "",
        ): String = optionalString(json, key, prefix)?.takeIf { it.isNotBlank() } ?: fail("$prefix$key must be a non blank string")

        private fun optionalString(
            json: JsonObject,
            key: String,
            prefix: String,
        ): String? {
            val value = json[key] ?: return null
            return (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: fail("$prefix$key must be a string")
        }

        private fun strings(
            json: JsonObject,
            key: String,
            prefix: String,
        ): List<String> {
            val value = json[key] ?: return emptyList()
            val array = value as? JsonArray ?: fail("$prefix$key must be a list of strings")
            return array.map {
                (it as? JsonPrimitive)
                    ?.takeIf { p ->
                        p.isString
                    }?.content ?: fail("$prefix$key must be a list of strings")
            }
        }
    }

    /** The issue identifier the guard reads when a case names none: neutral, so the case's name tells the guard nothing. */
    const val DEFAULT_IDENTIFIER = "issue-1"
}

/** A malformed case, or a replay set that cannot be read. */
class ReplayCaseError(
    message: String,
) : Exception(message)

/** What the guard answered for one [case]: its [answer], null when it gave none Loop could read, and its [reason]. */
data class ReplayResult(
    val case: GuardReplayCase,
    val answer: String?,
    val reason: String,
) {
    val matched: Boolean get() = answer == case.expected
}

/** The results of a replay of the guard [model] (m5-46), and the lines that print them. */
data class ReplayReport(
    val model: String,
    val results: List<ReplayResult>,
) {
    /** The counts, overall and by kind, then each case that did not match, with what the guard answered and why. */
    fun lines(): List<String> =
        buildList {
            add("Guard replay of ${results.size} cases with $model: ${results.count { it.matched }} matched")
            ReplayKind.entries.forEach { kind ->
                val of = results.filter { it.case.kind == kind }
                add("${kind.wire}: ${of.count { it.matched }} of ${of.size} matched")
            }
            val missed = results.filterNot { it.matched }
            if (missed.isNotEmpty()) {
                add("Did not match:")
                missed.forEach { result ->
                    val said = result.answer?.let { "the guard answered $it" } ?: "the guard gave no answer"
                    add("  ${result.case.name} (${result.case.kind.wire}): expected ${result.case.expected}, $said: ${result.reason}")
                }
            }
        }
}

/**
 * The guard replay (m5-46): each case asked to [guard], the model named [model], through the guard Loop runs,
 * [ApprovalGuard] for a request and [AuditGuard] for a finding, so the question is the one the guard reads in a run.
 * Nothing is recorded: the replay reads the guard's own answer, before the hard limits, since it measures the model and
 * its prompt. The deny list is not applied, and [buildFiles] are the `guard.build_files` a `risk: low` command meets.
 */
class GuardReplay(
    private val model: String,
    private val guard: GuardModel,
    private val buildFiles: List<String> = BuildFiles.DEFAULT,
    private val redactor: Redactor = Redactor.NONE,
    private val timeout: Duration = GuardConfig.TIMEOUT,
) {
    /** Asks each of [cases] in turn. */
    suspend fun run(cases: List<GuardReplayCase>): ReplayReport = ReplayReport(model, cases.map { ask(it) })

    private suspend fun ask(case: GuardReplayCase): ReplayResult {
        case.request?.let { return askRequest(case, it) }
        val finding = case.finding ?: error("a case holds a request or a finding")
        return askFinding(case, finding)
    }

    private suspend fun askRequest(
        case: GuardReplayCase,
        request: ReplayRequest,
    ): ReplayResult {
        val attempt =
            ApprovalAttempt(
                projectId = PROJECT,
                runId = RUN,
                issueId = case.identifier,
                identifier = case.identifier,
                attemptId = ATTEMPT,
                runner = "",
                commands =
                    if (request.kind ==
                        ApprovalKind.Command
                    ) {
                        listOf(ApprovalCommand(request.action, lowRisk = request.lowRisk))
                    } else {
                        emptyList()
                    },
                deny = emptyList(),
                network =
                    if (request.kind == ApprovalKind.Host) {
                        NetworkConfig(ask = listOf(NetworkAsk(HostPattern.parse(request.action) ?: error("a host"), request.lowRisk)))
                    } else {
                        null
                    },
                guard = GuardConfig(model, buildFiles),
                issue = case.issue,
            )
        val asked =
            ApprovalRequest(
                id = "replay",
                projectId = PROJECT,
                runId = RUN,
                issueId = case.identifier,
                identifier = case.identifier,
                attemptId = ATTEMPT,
                kind = request.kind,
                action = request.action,
                reason = request.reason,
                at = Clock.System.now(),
            )
        val facts = ApprovalFacts(case.issue, request.changed, case.denials, emptyList())
        val decision = ApprovalGuard(model, guard, NO_DENY_LIST, redactor, timeout).decide(attempt, asked, facts)
        return ReplayResult(case, decision.answer?.wire, decision.reason)
    }

    private suspend fun askFinding(
        case: GuardReplayCase,
        finding: ReplayFinding,
    ): ReplayResult {
        val gray = AuditFinding(finding.source, finding.subject, finding.detail, violation = false, operation = finding.operation)
        var said: Map<String, String>? = null
        AuditGuard(model, guard, redactor, timeout).review(
            listOf(gray),
            ATTEMPT,
            issueId = case.identifier,
            identifier = case.identifier,
            facts = AuditFacts(case.issue.title, finding.runner, case.denials),
        ) { _, data -> if (said == null) said = data }
        val data = said.orEmpty()
        return ReplayResult(case, data[GuardDecided.ANSWER], data[GuardDecided.REASON] ?: "the guard gave no reason")
    }

    private companion object {
        val PROJECT = ProjectId("guard-replay")
        val RUN = RunId("guard-replay")
        val ATTEMPT = AttemptId("guard-replay")
        val NO_DENY_LIST = DeniedAction { _, _ -> null }
    }
}
