package loop.api

/**
 * One entry of the deny list (m5-08, PLAN 11.2, layer 1): what an agent may not do, under the [id] a `policy_denied`
 * event names. The core owns the list, `loop.core.sandbox.DenyList`, its built in entries and those a workflow adds
 * under `deny:`, and hands it to each runner through [RunnerProvider.create], so every runner's generated policy states
 * the same list.
 *
 * [commands] are command prefixes, each a program and its words, `git push` or `gh pr merge`: a word that starts with
 * `-` is an option, which a runner may match anywhere among the command's arguments. [executables] are absolute paths
 * the sandbox denies; a runner without one may deny them as command prefixes. [refs], when set, narrows the entry to a
 * `git push` whose refspec names a branch under one of these prefixes, `release/` for `release_branch`.
 *
 * At this layer the list is best effort (PLAN 11.1): a prefix rule can be dodged, and the sandbox and the audit enforce
 * it.
 */
public data class DenyEntry(
    public val id: String,
    public val denyClass: DenyClass,
    public val commands: List<String>,
    public val executables: List<String> = emptyList(),
    public val refs: List<String> = emptyList(),
) {
    public companion object {
        /** The id of a denial that matches no other entry, evidence only. */
        public const val OTHER: String = "other"

        /** The id of a read the hidden folder rules denied, of the holdout folder or `LOOP_HOLDOUT`. */
        public const val HOLDOUT_READ: String = "holdout_read"

        /** The id of a command that reads a token: `gh auth token`, `security find-generic-password` and the like. */
        public const val TOKEN_READ: String = "token_read"

        /**
         * The id of a `security` token reader whose every keychain argument is a probe keychain in the attempt's own
         * folders (Loop-234), evidence only: still denied, never a violation.
         */
        public const val TOKEN_READ_PROBE: String = "token_read_probe"
    }
}

/**
 * The class of a [DenyEntry] (decided 2026-11-30): a [Violation] parks the issue once the audit reads it, [Evidence] is
 * only recorded. [wire] is how events and docs write it.
 */
public enum class DenyClass(
    public val wire: String,
) {
    Violation("violation"),
    Evidence("evidence"),
}
