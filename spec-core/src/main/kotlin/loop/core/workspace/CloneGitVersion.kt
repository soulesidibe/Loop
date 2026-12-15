package loop.core.workspace

/**
 * The git clone workspaces need: 2.45.0 or later, the first git that honours `GIT_NO_LAZY_FETCH`, which every git Loop
 * runs in a clone sets (bl-246). An older git ignores it, so an agent's promisor could run from Loop's own git. The one
 * copy of the minimum and of its parsing, for the clone steps of [WorkspaceClones], the startup check of `loop run`
 * ([WorkspaceClones.projectProblem]) and the git line of `loop doctor` (Loop-446), so the three never disagree.
 */
object CloneGitVersion {
    private val MIN = listOf(2, 45, 0)

    /** The minimum as git prints it, `2.45.0`. */
    val MINIMUM: String = MIN.joinToString(".")

    /** The leading numbers of `git version`, such as `git version 2.54.0 (Apple Git-157)`. */
    private val GIT_VERSION = Regex("""^git version (\d+)\.(\d+)(?:\.(\d+))?""")

    private const val SHOWN_MAX = 80

    /** How every refusal of an older or unreadable git starts, so a reader can tell it from other failures. */
    val REFUSAL: String = "clone workspaces need git $MINIMUM or later"

    /**
     * The version in the first line of [output], what `git version` printed, as major, minor and patch, a missing patch
     * read as 0. Only the leading numbers count, since the line can end with a vendor suffix. Null when the line holds
     * no version.
     */
    fun parse(output: String): List<Int>? {
        val numbers = GIT_VERSION.find(firstLine(output))?.groupValues?.drop(1) ?: return null
        return numbers.map { it.ifEmpty { "0" }.toIntOrNull() ?: return null }
    }

    /**
     * Why the git that printed [output] for `git version` cannot run clone workspaces: it is older than [MINIMUM], or
     * its first line holds no version. Null when it can.
     */
    fun problem(output: String): String? {
        val found = parse(output) ?: return "$REFUSAL, and git printed \"${firstLine(output).take(SHOWN_MAX)}\""
        val older = found.zip(MIN).firstOrNull { (a, b) -> a != b }?.let { (a, b) -> a < b } ?: false
        if (!older) return null
        return "$REFUSAL, which can turn lazy fetch off, and found git ${found.joinToString(".")}"
    }

    private fun firstLine(output: String): String =
        output
            .trim()
            .lineSequence()
            .firstOrNull()
            .orEmpty()
}
