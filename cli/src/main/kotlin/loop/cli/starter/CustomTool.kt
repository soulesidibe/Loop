package loop.cli.starter

import loop.cli.Host
import loop.cli.InitCommand
import loop.core.sandbox.HostPattern
import loop.core.sandbox.Profiles
import loop.core.sandbox.SandboxCheck
import loop.core.sandbox.SandboxConfig
import loop.core.workflow.WorkflowError
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.io.path.name

/** An answer of the user as init reads it: what it gives, or why it cannot work, a sentence without its period. */
internal sealed interface Read<out T> {
    class Given<T>(
        val value: T,
    ) : Read<T>

    class Refused(
        val reason: String,
    ) : Read<Nothing>
}

/**
 * The setup of a tool that no [ProjectType] knows, from what the user answers at a terminal: the hosts of its packages,
 * the variable that names its cache, and the folder of the tool itself. `docs/custom-language.md` explains each part.
 */
internal class CustomTool(
    private val host: Host,
    /** The executable of a name on the `PATH`, or null. */
    private val tool: (name: String) -> Path?,
) {
    /** The hosts of [answer], names split by commas or blanks, each at port 443 when it names none. */
    fun hosts(answer: String): Read<List<SandboxHost>> {
        val hosts =
            answer.split(HOST_SEPARATOR).filter { it.isNotEmpty() }.map { text ->
                // An address is left out: YAML reads the brackets of an IPv6 one, and a private one needs local: true.
                val pattern =
                    HostPattern.parse(text)?.takeIf {
                        it.host
                            .substringAfterLast('.')
                            .first()
                            .isLetter()
                    }
                        ?: return Read.Refused("$text is not a host name. Write it as registry.example.com:443")
                val gitHub = if (pattern.host == "github.com") "Through it an agent can reach any public repository there." else null
                SandboxHost(pattern.copy(port = pattern.port ?: HTTPS).toString(), gitHub)
            }
        return Read.Given(hosts.distinctBy { it.name })
    }

    /**
     * The cache variables of [answer], split by commas, each `NAME` or `NAME=folder`. A tool that writes its cache in the
     * home folder by itself is no use: the agent's `HOME` is not the one of a check, so only a variable gives both the
     * same folder. With no folder, the variable gets one of Loop's own, such as `~/.zig-loop` for `ZIG_GLOBAL_CACHE_DIR`.
     */
    fun cache(answer: String): Read<List<SandboxVariable>> {
        val variables =
            answer.split(',').map { it.trim() }.filter { it.isNotEmpty() }.map { text ->
                val name = text.substringBefore('=').trim()
                if (!VARIABLE.matches(name)) {
                    return Read.Refused("$text names no variable. Write the variable that the tool reads, such as TOOL_CACHE_DIR")
                }
                val own = "~/.${name.trim('_').substringBefore('_').lowercase()}-loop"
                val folder = if ('=' in text) text.substringAfter('=').trim() else own
                (nameRefusal(name) ?: folderRefusal(folder, own))?.let { return Read.Refused(it) }
                SandboxVariable(name, folder)
            }
        return Read.Given(variables.distinctBy { it.name })
    }

    /** The sandbox setup of [command] with these [hosts] and [cache] variables. */
    fun sandbox(
        command: String?,
        hosts: List<SandboxHost>,
        cache: List<SandboxVariable>,
    ): SandboxSetup {
        val name = command?.let(::toolName)
        val folders = name?.let(tool)?.let(::openFolders).orEmpty()
        val comment = "The sandboxed processes get a cache of their own. The check after an attempt has no network and reads it."
        return SandboxSetup(
            comment = if (cache.isEmpty()) emptyList() else listOf(comment),
            env = cache,
            writable = cache.map { yamlValue(it.value) }.distinct(),
            readHome = folders.map(::yamlValue),
            readHomeNames = if (folders.isEmpty()) emptyList() else listOfNotNull(name),
            hosts = hosts,
        )
    }

    /** The line on a tool of [command] under the home folder that init leaves closed, or none. */
    fun closedTool(command: String?): List<String> {
        val name = command?.let(::toolName) ?: return emptyList()
        val folder = tool(name)?.takeIf { openFolders(it).isEmpty() }?.parent ?: return emptyList()
        if (host.underHome(folder) == null && !holdsHome(folder)) return emptyList()
        return listOf("$name is in $folder, which the sandbox keeps closed. Move it to a folder of its own.")
    }

    /**
     * The folders of [tool] under the home folder: its own, its real file's and the `lib` beside a `bin`, where a tool
     * such as Elixir keeps its code. Never one that may hold a login.
     */
    private fun openFolders(tool: Path): List<String> {
        val real = runCatching { tool.toRealPath().parent }.getOrNull()
        val lib = real?.takeIf { it.name == "bin" }?.resolveSibling("lib")?.takeIf { Files.isDirectory(it) }
        return (host.toolFolders(tool) + listOfNotNull(lib?.let(host::underHome)))
            .distinct()
            .filter { !mayHoldLogin(resolved(it)) }
    }

    /** Why `sandbox.env` refuses the variable [name], as [SandboxConfig] says it when it reads the workflow, or null. */
    private fun nameRefusal(name: String): String? =
        try {
            val block = mapOf("kind" to SandboxConfig.NONE, "env" to mapOf(name to "/"))
            SandboxConfig.parse(block, SandboxCheck.NONE, { Path(it) })
            null
        } catch (e: WorkflowError.InvalidConfig) {
            e.message?.substringAfter("sandbox.env.")
        }

    /** Why the sandboxed processes cannot get [folder] as a cache to write, or null. [own] is one they can get. */
    private fun folderRefusal(
        folder: String,
        own: String,
    ): String? {
        val path = resolved(folder)
        val why =
            when {
                '$' in folder || !path.isAbsolute -> return "$folder is not a full path. Write it as $own"
                holdsHome(path) -> "is or holds your home folder"
                mayHoldLogin(path) -> "can hold a login"
                overlaps(path, host.workingDir) -> "is in or holds this project"
                else -> return null
            }
        return "$folder $why. Give the cache a folder of its own, such as $own"
    }

    private fun holdsHome(folder: Path): Boolean = real(host.home).startsWith(real(folder))

    /** Whether [folder] is in, or holds, a place of the home folder where a tool keeps a login, there or not yet. */
    private fun mayHoldLogin(folder: Path): Boolean = (LOGINS.map(host.home::resolve) + listOf(host.loopHome)).any { overlaps(folder, it) }

    private fun overlaps(
        one: Path,
        other: Path,
    ): Boolean = real(one).let { a -> real(other).let { b -> a.startsWith(b) || b.startsWith(a) } }

    /** [folder] with its `~` as the home folder. Another user's `~name` stays, and is no full path. */
    private fun resolved(folder: String): Path =
        when {
            folder == "~" -> host.home
            folder.startsWith("~/") -> host.home.resolve(folder.removePrefix("~/").trimStart('/'))
            else -> Path(folder)
        }.normalize()

    /** [path] with the links of the part that exists followed, so a link cannot hide where it leads. */
    private fun real(path: Path): Path {
        val absolute = path.toAbsolutePath().normalize()
        val there = generateSequence(absolute) { it.parent }.firstOrNull { Files.exists(it) } ?: return absolute
        return runCatching { there.toRealPath().resolve(there.relativize(absolute)) }.getOrDefault(absolute).normalize()
    }

    companion object {
        const val DOCS = "https://github.com/soulesidibe/Loop/blob/main/docs/custom-language.md"

        private const val HTTPS = 443

        private val HOST_SEPARATOR = Regex("""[,\s]+""")

        private val VARIABLE = Regex("[A-Za-z_][A-Za-z0-9_]*")

        private val ASSIGNMENT = Regex("[A-Za-z_][A-Za-z0-9_]*=.*")

        /** Where tools keep a login under the home folder: what every profile denies, then the usual places of others. */
        private val LOGINS =
            Profiles.SECRET_FOLDERS + Profiles.SECRET_FILES +
                listOf(
                    "Library/Keychains",
                    ".claude",
                    ".codex",
                    ".gemini",
                    ".gnupg",
                    ".kube",
                    ".azure",
                    ".config/gcloud",
                    ".local/share/opencode",
                    ".npmrc",
                    ".pypirc",
                    ".cargo/credentials.toml",
                    ".gem/credentials",
                    ".m2/settings.xml",
                    ".gradle/gradle.properties",
                    ".composer/auth.json",
                    ".hex/hex.config",
                )

        /** The first word of [command] after its `NAME=value` words. */
        private fun toolName(command: String): String? = command.split(' ').firstOrNull { it.isNotEmpty() && !ASSIGNMENT.matches(it) }

        /**
         * The example of `verify.guards`, a comment that becomes a setting when one `#` goes from each line: a line of
         * text has two. The guards compare with `main`, so another [base] is named. For Linux, where init writes no
         * `guards` of its own.
         */
        fun guardsExample(base: String?): List<String> =
            explained("Loop cannot tell which tests this project has", from = "guards:") +
                "#guards:" +
                listOfNotNull(DENY, base?.takeIf { it != "main" }?.let { "base: $it" }).map { "#  $it" } +
                LANGUAGES.map { "#  $it" }

        /** The same example for the `guards` that init writes on macOS, which already have a base: their other keys. */
        fun testsExample(): List<String> =
            explained("Loop found no test that it can read", from = "deny:") + (listOf(DENY) + LANGUAGES).map { "#$it" }

        private fun explained(
            why: String,
            from: String,
        ): List<String> =
            """
            |# The test guards are off: $why. They refute a result that deletes tests,
            |# skips them or weakens their assertions. To turn them on, change the patterns, remove the first # of each line
            |# from $from on, and run loop doctor. For a language Loop knows, its name is enough: languages: [python]
            |# See $DOCS
            """.trimMargin().lines()

        const val DENY = "deny: [deleted_tests, added_skips, weaker_assertions]"

        private val LANGUAGES =
            """
            |languages:
            |  - name: my-language
            |    files: ["test/**/*.ext", "**/*_test.ext"]
            |    # Java regular expressions. The first group of test is the name of the test.
            |    test: '^\s*test\s+"([^"]+)"'
            |    skip: '\bskip\b'
            |    assertion: '\b(?:assert|expect)\w*'
            |    line_comment: "//"
            """.trimMargin().lines()

        /**
         * The last lines of init on [check], of a tool it does not know: what is not set up, and where to read how.
         * [guarded] when init turned on the test guards for the tests it found.
         */
        fun nextSteps(
            check: StarterCheck,
            sandboxed: Boolean,
            guarded: Boolean,
        ): List<String> {
            val missing =
                listOfNotNull(
                    "the package hosts".takeIf { sandboxed && check.sandbox.hosts.isEmpty() },
                    "the cache folder".takeIf { sandboxed && check.sandbox.env.isEmpty() },
                    "the test guards".takeIf { !guarded },
                )
            if (missing.isEmpty()) return emptyList()
            val guards =
                "To turn on the test guards, fill in the guards example in ${InitCommand.WORKFLOW}. " +
                    "loop doctor then shows how many tests your patterns find."
            return listOfNotNull(
                "Not set up yet for this project: ${missing.joinedWith("and")}.",
                guards.takeIf { check.guards.isNotEmpty() && !guarded },
                "See $DOCS",
            )
        }
    }
}

/** The words as `a, b <word> c`. */
internal fun List<String>.joinedWith(word: String): String =
    if (size <= 2) joinToString(" $word ") else dropLast(1).joinToString(", ") + " $word " + last()
