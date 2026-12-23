package loop.cli.starter

/**
 * A type of project that `loop init` knows, such as Gradle or a Swift package. A new type is one file with an object of
 * this interface, one line in [PROJECT_TYPES] and one test file: no other code of `loop init` names a type.
 */
internal fun interface ProjectType {
    /**
     * The check of [folder], or null when it holds no project of this type. The first type of [PROJECT_TYPES] with a
     * check wins. A type that must give way to a later one gives null, from the [ProjectFolder.names] it sees. A type
     * with several tools, such as npm, pnpm and yarn, chooses between them here.
     */
    fun check(folder: ProjectFolder): StarterCheck?
}

/** The check `loop init` offers, with all that the type of the project changes in the workflow and in the last lines. */
internal class StarterCheck(
    /** The command, or null for a placeholder that fails until the user sets one. */
    val command: String?,
    /** The comment lines above the check, without `#`. Above a placeholder, they say which command to set. */
    val comment: List<String> = emptyList(),
    val sandbox: SandboxSetup = SandboxSetup.NONE,
    /** Lines for the end of `loop init`, before the sign in and the first run. */
    val nextSteps: List<String> = emptyList(),
    /** Whether a typed command runs the same tool, so that it needs the same [sandbox] and [nextSteps]. */
    private val runsTool: (command: String) -> Boolean = { false },
    /** Whether no type knows the tool, so that init asks the user about it, see [CustomTool]. */
    val custom: Boolean = false,
    /** The lines after the checks on `verify.guards`, comments with their `#`. */
    val guards: List<String> = emptyList(),
) {
    /** The check of a [command] the user typed in place of this one. */
    fun typed(command: String): StarterCheck =
        if (runsTool(command)) StarterCheck(command, sandbox = sandbox, nextSteps = nextSteps) else StarterCheck(command, custom = true)

    companion object {
        /** The check of a folder where no type is found. */
        val UNKNOWN =
            StarterCheck(null, comment = listOf("Set the check command, the one that builds and tests this project."), custom = true)

        /** Whether a typed command starts with [tool], for [runsTool]. */
        fun startsWith(tool: String): (command: String) -> Boolean = { it == tool || it.startsWith("$tool ") }

        /** Whether a typed command holds one of [tools] as a word, for a [runsTool] whose command sets a variable first. */
        fun uses(vararg tools: String): (command: String) -> Boolean = { command -> command.split(' ').any { it in tools } }
    }
}

/**
 * The part of `sandbox:` that a tool needs, written only where Loop has a sandbox. The folders and files are written as
 * they are given, so one that may hold a space or a quote goes through [yamlValue] first.
 */
internal class SandboxSetup(
    /** The comment lines above [env], without `#`: why the tool needs this setup. */
    val comment: List<String> = emptyList(),
    val env: List<SandboxVariable> = emptyList(),
    val writable: List<String> = emptyList(),
    val readOnly: List<String> = emptyList(),
    /** The folders of the tool under the home folder, as `~/...`, added to those of the agent CLI. */
    val readHome: List<String> = emptyList(),
    /** What [readHome] holds, as its comment names it after "the agent CLI", such as "the JDKs". */
    val readHomeNames: List<String> = emptyList(),
    /** The hosts to open. */
    val hosts: List<SandboxHost> = emptyList(),
    /**
     * The comment lines, without `#`, on a host that the tool needs and that `loop init` leaves closed: why, and how to
     * open it. When this project is known to need the host, say it in [StarterCheck.nextSteps] too.
     */
    val closedHosts: List<String> = emptyList(),
) {
    /** This setup with [other] after it, for a type that builds on another one. */
    operator fun plus(other: SandboxSetup): SandboxSetup =
        SandboxSetup(
            comment = comment + other.comment,
            env = env + other.env,
            writable = writable + other.writable,
            readOnly = readOnly + other.readOnly,
            readHome = readHome + other.readHome,
            readHomeNames = readHomeNames + other.readHomeNames,
            hosts = hosts + other.hosts,
            closedHosts = closedHosts + other.closedHosts,
        )

    companion object {
        /** The setup of a check whose tool is not known: the sandbox alone. */
        val NONE = SandboxSetup()
    }
}

/** A variable of `sandbox.env`, its [value] as it is, with no YAML quotes, and a [comment] line above it, without `#`. */
internal class SandboxVariable(
    val name: String,
    val value: String,
    val comment: String? = null,
)

/** A host to open, as `name:port` or `*.name`, with no YAML quotes, and a [comment] line above it, without `#`. */
internal class SandboxHost(
    val name: String,
    val comment: String? = null,
)
