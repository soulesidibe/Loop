package loop.cli.starter

import loop.core.workflow.KeychainKeys
import java.nio.file.Path
import java.util.regex.Pattern
import kotlin.io.path.extension
import kotlin.io.path.fileSize
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.notExists
import kotlin.io.path.readText

/**
 * The GitHub Actions workflows of a project that run for a pull request Loop opens, or for the push of its branch
 * `loop/<workspace key>`: the names of their [files], and of those the [unread] ones, which Loop could not read. Loop
 * merges after these runs, so a doubt is a run: a "no run" by mistake could merge before a run that starts late.
 */
internal data class ActionsWorkflows(
    val files: List<String>,
    val unread: List<String>,
) {
    /** Whether at least one workflow runs. */
    val run: Boolean get() = files.isNotEmpty()

    companion object {
        private const val FOLDER = ".github/workflows"
        private const val MAX_BYTES = 1_000_000L

        /** Workflows that Loop cannot read, so a run. */
        val UNKNOWN = ActionsWorkflows(listOf(FOLDER), listOf(FOLDER))

        /** The workflows of the [project] folder that run for a pull request to [base], null when it is not known. */
        fun of(
            project: Path,
            base: String?,
        ): ActionsWorkflows {
            val folder = project.resolve(FOLDER)
            if (folder.notExists()) return ActionsWorkflows(emptyList(), emptyList())
            val entries =
                runCatching { folder.listDirectoryEntries() }.getOrElse { return UNKNOWN }
            // Like GitHub, only the files directly in the folder. True for a run, null for a file that Loop cannot read.
            val answers =
                entries
                    .filter { it.extension.lowercase() in setOf("yml", "yaml") && !it.isDirectory() }
                    .sortedBy { it.name }
                    .associate { it.name to text(it)?.let(WorkflowTriggers::read)?.run(base) }
            return ActionsWorkflows(answers.filterValues { it != false }.keys.toList(), answers.filterValues { it == null }.keys.toList())
        }

        private fun text(file: Path): String? = runCatching { file.takeIf { it.fileSize() <= MAX_BYTES }?.readText() }.getOrNull()
    }
}

/**
 * The `on` of one workflow: its scalars by key, such as `on.push.branches[0]`, and the events [bare] of any value, which
 * have no scalar. https://docs.github.com/en/actions/reference/workflows-and-actions/workflow-syntax#on has the rules.
 */
private class WorkflowTriggers(
    private val on: Map<String, String>,
    private val bare: Set<String>,
) {
    /**
     * Whether it runs for a pull request to [base] or for the push of its branch. The other events do not count: Loop
     * causes none of them, or their run is on another commit than the head of the pull request, the only one the CI wait
     * reads. So `merge_group` runs on the commit of a merge queue, `workflow_run` on the default branch, and
     * `workflow_call` in the run of its caller, a workflow of its own here.
     */
    fun run(base: String?): Boolean =
        // The first push of Loop creates the branch.
        named(CREATE) || (named(PUSH) && pushRuns()) || PULL_REQUESTS.any { named(it) && pullRequestRuns(it, base) }

    private fun named(event: String): Boolean =
        event in bare ||
            on.any { (key, value) ->
                "on.$event".let { key == it || key.startsWith("$it.") || key.startsWith("$it[") } ||
                    (value == event && EVENT_VALUE.matches(key))
            }

    /** Without a branch filter, one on tags alone leaves out each branch. */
    private fun pushRuns(): Boolean =
        branchFilter(PUSH, LoopBranches) ?: (strings("$PUSH.tags").isEmpty() && strings("$PUSH.tags-ignore").isEmpty())

    private fun pullRequestRuns(
        event: String,
        base: String?,
    ): Boolean {
        val types = strings("$event.types")
        return (types.isEmpty() || types.any { it !in OTHER_TYPES }) && (base == null || branchFilter(event, OneBranch(base)) ?: true)
    }

    /** Whether the branch filter of [event] can take one of [branches], null when there is none. */
    private fun branchFilter(
        event: String,
        branches: Branches,
    ): Boolean? {
        val only = strings("$event.branches")
        val ignored = strings("$event.branches-ignore")
        return when {
            only.isEmpty() && ignored.isEmpty() -> null
            // GitHub refuses both together, only exceptions, and an exception to branches-ignore: a doubt.
            only.isNotEmpty() && ignored.isNotEmpty() -> true
            only.all { it.startsWith("!") } && ignored.isEmpty() -> true
            ignored.any { it.startsWith("!") } -> true
            ignored.isNotEmpty() -> ignored.none { pattern -> regex(pattern)?.let(branches::all) == true }
            // The last pattern that matches wins.
            else ->
                only.fold(false) { taken, pattern ->
                    if (pattern.startsWith("!")) {
                        taken && regex(pattern.drop(1))?.let(branches::all) != true
                    } else {
                        taken || regex(pattern)?.let(branches::some) != false
                    }
                }
        }
    }

    /** The value of [key] below `on`, one string or a list. */
    private fun strings(key: String): List<String> = on.filterKeys { it == "on.$key" || it.startsWith("on.$key[") }.values.toList()

    companion object {
        private const val CREATE = "create"
        private const val PUSH = "push"
        private val PULL_REQUESTS = setOf("pull_request", "pull_request_target")
        private val EVENTS = PULL_REQUESTS + PUSH + CREATE

        /** `on: push` and `on: [push]`. */
        private val EVENT_VALUE = Regex("""on(\[\d+])?""")

        /**
         * The types of a pull request event that neither Loop nor GitHub causes before the merge. Not in it, beside the
         * three default types: `edited`, since Loop can write the text again, and `review_requested`, since Loop and a
         * CODEOWNERS file ask for reviews.
         */
        private val OTHER_TYPES =
            setOf(
                "assigned",
                "unassigned",
                "labeled",
                "unlabeled",
                "milestoned",
                "demilestoned",
                "closed",
                "converted_to_draft",
                "ready_for_review",
                "locked",
                "unlocked",
                "enqueued",
                "dequeued",
                "review_request_removed",
                "auto_merge_enabled",
                "auto_merge_disabled",
            )

        private val NOTHING = setOf("", "{}", "[]", "~", "null")
        private const val MARKER = "---"
        private val MARKER_IN_TEXT = Regex("""^\s+---\s*$""")
        private val COMMENT = Regex("""(^|\s)#.*$""")
        private val ON = Regex("""^(on|"on"|'on')\s*:(?=\s|$)""")
        private val NEXT_KEY = Regex("""^["']?(name|run-name|permissions|env|defaults|concurrency|jobs)["']?\s*:.*""")
        private val INDEX = Regex("""(\[\d+])+$""")
        private val WORD =
            Regex("""(?<![\w-])(pull_request_target|pull_request|push|create|branches-ignore|branches|tags-ignore|tags)(?![\w-])""")

        /** The triggers in the [text] of a workflow, null when Loop cannot read them. */
        fun read(text: String): WorkflowTriggers? {
            val lines = text.removePrefix("\uFEFF").lines().let(::withoutFirstMarker)
            if (lines.any { it.trimEnd() == MARKER }) return null
            val on = scalars(lines)?.filterKeys { it == "on" || it.startsWith("on.") || it.startsWith("on[") } ?: return null
            val written = triggerText(lines) ?: return null
            if (written.filterNot { it.isWhitespace() } in NOTHING) return null
            // A map in the list of events is no workflow.
            if (on.keys.any { it.startsWith("on[") && !EVENT_VALUE.matches(it) }) return null
            // A # in a string looks like a comment below, and could hide a word.
            if (on.values.any { '#' in it && WORD.containsMatchIn(it) }) return null

            // The scalars leave out a key with no value, such as `pull_request:`. So each word of the text that they do
            // not have is an event with no filter, or a filter that Loop cannot read.
            val inText = words(written)
            val inScalars = on.values.flatMap(::words) + keys(on).flatMap(::words)
            val bare = EVENTS.filterTo(mutableSetOf()) { event -> inText.count { it == event } > inScalars.count { it == event } }
            val complete = (inText - bare).sorted() == (inScalars - bare).sorted()
            return if (complete || bare.isNotEmpty()) WorkflowTriggers(on, bare) else null
        }

        /** The scalars of the YAML in [lines] by key, from the reader of a front matter, which ends at a marker line. */
        private fun scalars(lines: List<String>): Map<String, String>? {
            val yaml = lines.map { if (MARKER_IN_TEXT.matches(it)) it.replace(MARKER, "- --") else it }
            return KeychainKeys.scalars((listOf(MARKER) + yaml + MARKER).joinToString("\n")).getOrNull()
        }

        private fun withoutFirstMarker(lines: List<String>): List<String> {
            val first = lines.indexOfFirst { it.isNotBlank() && !it.startsWith("#") }
            return if (first >= 0 && lines[first].trimEnd() == MARKER) lines.drop(first + 1) else lines
        }

        /** The text of the one `on` key at the top, without comments, null when there is no such key or a second one. */
        private fun triggerText(lines: List<String>): String? {
            val start = lines.indices.singleOrNull { ON.containsMatchIn(lines[it]) } ?: return null
            val block = listOf(lines[start].replace(ON, "")) + lines.drop(start + 1).takeWhile { !NEXT_KEY.matches(it) }
            return block.joinToString("\n") { it.replace(COMMENT, "") }
        }

        private fun words(text: String): List<String> = WORD.findAll(text).map { it.value }.toList()

        /** The name of each key at or above a scalar, once for each place it is written. */
        private fun keys(scalars: Map<String, String>): List<String> =
            scalars.keys
                .flatMap { path -> path.indices.filter { path[it] == '.' }.map { path.take(it) } + path }
                .map { it.replace(INDEX, "") }
                .distinct()
                .map { it.substringAfterLast('.') }
    }
}

/** The branch names that a filter pattern is asked about. */
private interface Branches {
    /** Whether [pattern] can match one of them. */
    fun some(pattern: Pattern): Boolean

    /** Whether [pattern] matches each of them for sure. */
    fun all(pattern: Pattern): Boolean
}

private class OneBranch(
    private val name: String,
) : Branches {
    override fun some(pattern: Pattern): Boolean = pattern.matcher(name).matches()

    override fun all(pattern: Pattern): Boolean = some(pattern)
}

/** The branches of Loop, `loop/<workspace key>`. The key comes from an issue, so no name is known yet. */
private object LoopBranches : Branches {
    private const val PREFIX = "loop/"

    /** Keys so different that only a pattern with a wildcard matches them all: each kind of character, and a long key. */
    private val KEYS = listOf("a", "Z", "0", ".", "_", "-", "acme_Widgets.x-12-0123456789abcdef")

    /** At the end of the prefix, a pattern that wants more characters, or takes more, can still match a branch. */
    override fun some(pattern: Pattern): Boolean = pattern.matcher(PREFIX).run { matches() || hitEnd() }

    override fun all(pattern: Pattern): Boolean = KEYS.all { pattern.matcher(PREFIX + it).matches() }
}

private val PATTERN_PART = Regex("""\\(.)|(\*\*)|(\*)|([?+])|(\[[A-Za-z0-9-]+])|([^\\\[])""")

/** A filter pattern of GitHub as a regular expression, null when Loop cannot read it. */
private fun regex(pattern: String): Pattern? {
    val written = StringBuilder()
    var end = 0
    var repeatable = false
    for (part in PATTERN_PART.findAll(pattern)) {
        if (part.range.first != end) return null
        end = part.range.last + 1
        val (escaped, anything, name, repeat, oneOf, plain) = part.destructured
        // A second ? or + in a row means something else in a regular expression.
        if (repeat.isNotEmpty() && !repeatable) return null
        repeatable = repeat.isEmpty()
        written.append(
            when {
                repeat.isNotEmpty() -> repeat
                anything.isNotEmpty() -> "(?:.*)"
                name.isNotEmpty() -> "(?:[^/]*)"
                oneOf.isNotEmpty() -> oneOf
                else -> Pattern.quote(escaped + plain)
            },
        )
    }
    return if (end == pattern.length) runCatching { Pattern.compile(written.toString()) }.getOrNull() else null
}
