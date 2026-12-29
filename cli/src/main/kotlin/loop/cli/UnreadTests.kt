package loop.cli

import loop.api.HostGit
import loop.cli.starter.TestLanguageFinder
import loop.core.verify.WorkspaceGit
import loop.core.workflow.WorkflowFile
import kotlin.time.Duration

/** Tests that the deny guards of a workflow do not read: what `loop doctor` and `loop run` say, and the [fix], with no end mark. */
internal class UnreadTests(
    val found: String,
    val fix: String,
    /** The kinds whose guards do not read them. */
    val kinds: Set<String>,
) {
    /** The startup warning of `loop run`. */
    val warning: String get() = "$found. ${fix.replaceFirstChar { it.uppercase() }}"
}

/** How long the search may take, its git commands included, since `loop run` waits for it. */
internal val UNREAD_TESTS_LIMIT: Duration = TestLanguageFinder.TOTAL

/**
 * The languages that the project of [workflow] has tests in and that a kind with `guards.deny` does not name, so its
 * guards would not see one of these tests deleted. One for each language, with the `guards.languages` of each such kind.
 * It is only a warning: whatever fails, or takes over [limit], gives none, and nothing else reads it.
 */
internal fun unreadTests(
    workflow: WorkflowFile,
    hostEnv: Map<String, String>,
    limit: Duration = UNREAD_TESTS_LIMIT,
    git: String = HostGit.command(hostEnv),
): List<UnreadTests> {
    val guards =
        workflow.config.kinds
            ?.named
            .orEmpty()
            .mapNotNull { (kind, config) -> config.guards?.takeIf { it.deny.isNotEmpty() }?.let { kind to it } }
    if (guards.isEmpty()) return emptyList()
    val unread =
        try {
            // Two git commands, so both together end within the limit.
            TestLanguageFinder(WorkspaceGit(hostEnv, git, timeout = limit / 2), total = limit)
                .unread(workflow.path.parent, guards.map { it.second.languages }.toSet())
        } catch (e: Exception) {
            return emptyList()
        }
    return guards
        .flatMap { (kind, config) ->
            unread[config.languages].orEmpty().map { language ->
                // Whether the kind names the language to replace, which it must then take out.
                val named = language.insteadOf != null && language.insteadOf in config.namedLanguages
                (language to named) to kind
            }
        }.groupBy({ it.first }, { it.second })
        .map { (language, kinds) ->
            val (unreadLanguage, named) = language
            val (name, insteadOf) = unreadLanguage
            val title = TITLES[name] ?: name.replaceFirstChar { it.uppercase() }
            val lists = kinds.joinToString(" and ") { "kinds.$it.verify.guards.languages" }
            when {
                insteadOf == null ->
                    UnreadTests("this project has $title tests, but the guards do not read them", "add $name to $lists", kinds.toSet())
                else ->
                    UnreadTests(
                        "this project has $title tests, which the $insteadOf patterns of the guards miss",
                        if (named) "name $name instead of $insteadOf in $lists" else "add $name to $lists, where it replaces $insteadOf",
                        kinds.toSet(),
                    )
            }
        }
}

/** The languages whose name in a sentence is not their name in `guards.languages` with a capital. */
private val TITLES =
    mapOf(
        "javascript" to "JavaScript or TypeScript",
        "php" to "PHP",
        "csharp" to "C#",
        "cpp" to "C++",
    )
