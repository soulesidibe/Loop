package loop.api

/**
 * The rule of a base branch name (m2-26, Loop-221), one for the GitHub delivery that fetches it and the loader that
 * reads `delivery.pull_request.milestone_bases`, so a branch the map names is one the delivery fetches.
 */
public object BranchName {
    /**
     * True when [name] is a branch name Loop fetches and writes as `refs/loop/base/<name>`, by git's rules for a
     * ref name and a little stricter: not empty, at most 255 characters, no whitespace, control character or any of
     * `~^:?*[\`, no `..`, `@{` or `//`, not `@`, not starting with `-` or `/`, not ending with `/` or `.`, and no
     * part that starts with `.` or ends with `.lock`.
     */
    public fun isBase(name: String): Boolean =
        name.isNotEmpty() &&
            name.length <= MAX_LENGTH &&
            name.none { it.isWhitespace() || it.isISOControl() || it in FORBIDDEN } &&
            listOf("..", "@{", "//").none { it in name } &&
            name != "@" &&
            !name.startsWith("-") &&
            !name.startsWith("/") &&
            !name.endsWith("/") &&
            !name.endsWith(".") &&
            name.split('/').none { it.startsWith(".") || it.endsWith(".lock") }

    private const val MAX_LENGTH = 255

    private const val FORBIDDEN = "~^:?*[\\"
}
