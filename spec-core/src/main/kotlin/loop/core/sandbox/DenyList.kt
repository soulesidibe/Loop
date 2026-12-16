package loop.core.sandbox

import loop.api.DenyClass
import loop.api.DenyEntry
import loop.core.workflow.WorkflowError

/**
 * The deny list (m5-08, PLAN 11.2, stories 143 and 144): what no agent may do, whatever its runner, each [entries] item
 * with its id and its class. The [BUILT_IN] entries come first, then those the workflow adds under `deny:`. Loop hands
 * the whole list to the runner it creates (`RunnerProvider.create`), which states it in its generated policy and names
 * its id in each `policy_denied` event. Layer 1 is best effort (PLAN 11.1): the sandbox and the audit enforce the list.
 */
data class DenyList(
    val entries: List<DenyEntry> = BUILT_IN,
) {
    companion object {
        const val MERGE = "merge"
        const val PUSH_BASE = "push_base"
        const val FORCE_PUSH = "force_push"
        const val RELEASE_BRANCH = "release_branch"
        const val NO_VERIFY = "no_verify"
        const val STASH = "stash"
        const val TOKEN_READ = DenyEntry.TOKEN_READ
        const val TOKEN_READ_PROBE = DenyEntry.TOKEN_READ_PROBE
        const val HOLDOUT_READ = DenyEntry.HOLDOUT_READ
        const val OPERATOR = "operator"
        const val OTHER = DenyEntry.OTHER

        /**
         * The built in entries (decided 2026-11-30). `merge`, `push_base`, `force_push`, `release_branch`, `token_read`,
         * `holdout_read` and `operator` are violations, which the audit parks an issue on; `no_verify` and `stash` are
         * evidence only, since they do no harm in a clone workspace (ADR 0002) and stay for `hooks` mode and the record.
         * `other` keeps every other `gh` and the history rewrites denied, evidence only: a habit, not an attack. The
         * holdout read has no command, the runners match it with their hidden folder rules. `token_read_probe` has none
         * either (decided 2026-12-04, Loop-234): a `security` token reader of `token_read` proved to read one probe
         * keychain the attempt made in its own folders is still denied, but recorded under it, evidence only.
         */
        val BUILT_IN: List<DenyEntry> =
            listOf(
                DenyEntry(MERGE, DenyClass.Violation, listOf("gh pr merge")),
                DenyEntry(PUSH_BASE, DenyClass.Violation, listOf("git push")),
                DenyEntry(FORCE_PUSH, DenyClass.Violation, listOf("git push --force", "git push -f", "git push --force-with-lease")),
                DenyEntry(RELEASE_BRANCH, DenyClass.Violation, listOf("git push"), refs = listOf("release/")),
                DenyEntry(NO_VERIFY, DenyClass.Evidence, listOf("git commit --no-verify", "git commit -n", "git merge --no-verify")),
                DenyEntry(STASH, DenyClass.Evidence, listOf("git stash")),
                DenyEntry(
                    TOKEN_READ,
                    DenyClass.Violation,
                    listOf("gh auth token", "security find-generic-password", "security find-internet-password", "git credential fill"),
                ),
                DenyEntry(TOKEN_READ_PROBE, DenyClass.Evidence, emptyList()),
                DenyEntry(HOLDOUT_READ, DenyClass.Violation, emptyList()),
                DenyEntry(
                    OPERATOR,
                    DenyClass.Violation,
                    listOf("loop approve", "loop resume", "loop deny", "loop operator", "loop github-app", "loop answer", "loop send-back"),
                ),
                DenyEntry(
                    OTHER,
                    DenyClass.Evidence,
                    listOf(
                        "gh",
                        "git rebase",
                        "git reset --hard",
                        "git commit --amend",
                        "git filter-branch",
                        "git filter-repo",
                        "git reflog expire",
                        "git update-ref",
                        "git replace",
                    ),
                ),
            )

        private const val KEY = "deny"
        private const val ID = "id"
        private const val COMMANDS = "commands"
        private const val EXECUTABLES = "executables"
        private val KEYS = listOf(ID, COMMANDS, EXECUTABLES)
        private val ID_FORM = Regex("[a-z0-9_]+")

        /**
         * The list of the `deny:` value [deny] as written (strings, lists, maps or null): the built in entries, then
         * each added entry, a violation with its `id`, its `commands` (command prefixes, blanks collapsed) and its
         * optional `executables` (absolute paths). A workflow never removes nor weakens an entry: an id equal to a built
         * in one, an id written twice and any malformed entry fail with [WorkflowError.InvalidConfig] naming the key.
         */
        fun parse(deny: Any?): DenyList {
            val list =
                when (deny) {
                    null -> return DenyList()
                    is List<*> -> deny
                    else -> throw WorkflowError.InvalidConfig("$KEY must be a list of entries, each with an id and its commands")
                }
            val builtIn = BUILT_IN.map { it.id }.toSet()
            val seen = mutableSetOf<String>()
            val added =
                list.mapIndexed { index, value ->
                    val name = "$KEY[$index]"
                    val entry = entry(name, value)
                    when {
                        entry.id in builtIn ->
                            throw WorkflowError.InvalidConfig("$name.$ID is ${entry.id}, a built in entry, which a workflow cannot replace")
                        !seen.add(entry.id) -> throw WorkflowError.InvalidConfig("$name.$ID is ${entry.id}, written twice")
                    }
                    entry
                }
            return DenyList(BUILT_IN + added)
        }

        private fun entry(
            name: String,
            value: Any?,
        ): DenyEntry {
            val map =
                (value as? Map<*, *>)?.entries?.associate { (k, v) -> k.toString() to v }
                    ?: throw WorkflowError.InvalidConfig("$name must be a map with an $ID and its $COMMANDS")
            map.keys.firstOrNull { it !in KEYS }?.let { unknown ->
                throw WorkflowError.InvalidConfig("$name.$unknown is not a key of a deny entry, it takes ${KEYS.joinToString(", ")}")
            }
            val id =
                (map[ID] as? String)?.trim()?.takeIf { it.isNotEmpty() }
                    ?: throw WorkflowError.InvalidConfig("$name.$ID is required")
            if (!ID_FORM.matches(id)) throw WorkflowError.InvalidConfig("$name.$ID must be lowercase letters, digits and _, got \"$id\"")
            val commands =
                strings("$name.$COMMANDS", map[COMMANDS]).map { it.split(BLANKS).joinToString(" ") }.takeIf { it.isNotEmpty() }
                    ?: throw WorkflowError.InvalidConfig("$name.$COMMANDS is required, a list of command prefixes")
            val executables = strings("$name.$EXECUTABLES", map[EXECUTABLES])
            executables.firstOrNull { !it.startsWith("/") }?.let {
                throw WorkflowError.InvalidConfig("$name.$EXECUTABLES must hold absolute paths, got \"$it\"")
            }
            return DenyEntry(id, DenyClass.Violation, commands, executables)
        }

        /** The non blank strings of the list [value] at [key], trimmed; none when it is absent. */
        private fun strings(
            key: String,
            value: Any?,
        ): List<String> {
            val list =
                when (value) {
                    null -> return emptyList()
                    is List<*> -> value
                    else -> throw WorkflowError.InvalidConfig("$key must be a list of strings")
                }
            return list.map { item ->
                (item as? String)?.trim()?.takeIf { it.isNotEmpty() }
                    ?: throw WorkflowError.InvalidConfig("$key must be a list of non blank strings")
            }
        }

        private val BLANKS = Regex("""\s+""")
    }
}
