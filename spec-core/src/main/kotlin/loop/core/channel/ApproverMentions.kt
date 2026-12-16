package loop.core.channel

/**
 * op-07: the line that mentions the approvers in a comment that waits for them, so GitHub notifies each one, on the web,
 * by mail and on GitHub Mobile. When Loop posts as a GitHub App, its comments come from the App's bot, so the operator
 * learns of a question or an approval request only through this mention.
 */
object ApproverMentions {
    /** `For the approvers: @alice, @bob.`, null when [approvers] are null, the token's owner, or empty. */
    fun line(approvers: List<String>?): String? =
        approvers
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.takeIf { it.isNotEmpty() }
            ?.joinToString(", ", prefix = "For the approvers: ", postfix = ".") { "@$it" }

    /** [text] with [line] of [approvers] after a blank line, or [text] alone when there is none. */
    fun appended(
        text: String,
        approvers: List<String>?,
    ): String = line(approvers)?.let { "$text\n\n$it" } ?: text
}
