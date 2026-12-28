package loop.runner.claudecode

import loop.api.HostGit
import loop.runner.process.RunnerDoctor
import loop.runner.process.resolveExecutable
import java.nio.file.Path

/**
 * The git config of the agent (Loop-534): under a sandbox the agent profile keeps the owner's home folder closed, so git
 * stops on a `~/.gitconfig` it cannot read. Unless the agent env sets `GIT_CONFIG_GLOBAL` or `sandbox.read_home` opens
 * `~/.gitconfig`, the agent's `GIT_CONFIG_GLOBAL` is a file of the agent home ([ClaudeAgentHome.gitConfig]) that holds
 * the owner's `user.name` and `user.email` and nothing else of the owner's config: no alias, credential helper or include.
 */
data class AgentGitConfig(
    val name: String?,
    val email: String?,
) {
    /** The keys the owner's global config lacks, of `user.name` and `user.email`. */
    val missing: List<String> get() = listOfNotNull(NAME.takeIf { name == null }, EMAIL.takeIf { email == null })

    /** The config file: a `[user]` section with the keys the owner has, empty when the owner has neither. */
    fun text(): String {
        val keys = listOfNotNull(name?.let { "name" to it }, email?.let { "email" to it })
        if (keys.isEmpty()) return ""
        return "[user]\n" + keys.joinToString("") { (key, value) -> "\t$key = ${quoted(value)}\n" }
    }

    companion object {
        const val NAME = "user.name"
        const val EMAIL = "user.email"

        /**
         * The owner's `user.name` and `user.email`, read host side from the owner's global git config with exactly
         * [hostEnv] (its `HOME`, `XDG_CONFIG_HOME` and `GIT_CONFIG_GLOBAL`), includes followed. A key that is missing,
         * empty, or that git cannot read, git missing from the `PATH` of [hostEnv] for example, is null.
         */
        fun owner(
            hostEnv: Map<String, String>,
            probe: (List<String>, Map<String, String>) -> RunnerDoctor.Probe? = RunnerDoctor::probe,
        ): AgentGitConfig {
            val git = resolveExecutable("git", hostEnv, Path.of("/")).firstOrNull()?.let(HostGit::binary)?.toString()

            fun read(key: String): String? {
                git ?: return null
                val ran = probe(listOf(git, "config", "--global", "--includes", "--get", key), hostEnv) ?: return null
                return ran.stdout.trimEnd('\n').takeIf { ran.exitCode == 0 && it.isNotBlank() }
            }
            return AgentGitConfig(read(NAME), read(EMAIL))
        }

        /** [value] as a quoted git config value: backslash, quote, newline and tab escaped. */
        private fun quoted(value: String): String =
            value
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\t", "\\t")
                .let { "\"$it\"" }
    }
}
