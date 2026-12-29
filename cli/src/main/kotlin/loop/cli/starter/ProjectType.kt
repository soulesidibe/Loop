package loop.cli.starter

import loop.core.workflow.IosSandboxMode

/** Structured `type: ios_ui_test` check written by `loop init` for an iOS Xcode project. */
internal data class IosUiTestStarter(
    val containerPath: String,
    val isWorkspace: Boolean,
    val scheme: String,
    val sandboxMode: IosSandboxMode = IosSandboxMode.Sandboxed,
    val onlyTesting: List<String> = emptyList(),
)

/** The three iOS UI test choices offered by `loop init` when a project has a UI test target. */
internal enum class IosUiTestMode(
    val word: String,
) {
    SANDBOXED("sandboxed"),
    UNCONFINED("unconfined"),
    NONE("none"),
}

/**
 * A type of project that `loop init` knows, such as Gradle or a Swift package. A new type is one file with an object of
 * this interface, one line in [PROJECT_TYPES], its name in [PROJECT_TYPE_NAMES] and one test file: no other code of
 * `loop init` names a type.
 */
internal fun interface ProjectType {
    /**
     * The check of [folder], or null when it holds no project of this type. The first type of [PROJECT_TYPES] with a
     * check wins. A type that must give way to a later one gives null, from the [ProjectFolder.names] it sees. A type
     * with several tools, such as npm, pnpm and yarn, chooses between them here.
     */
    fun check(folder: ProjectFolder): StarterCheck?

    /**
     * Whether [folder] holds a project of this type with something to test, for [typesWithNoCheck]. A type overrides it
     * when its files say that there is no test, or when it gives way to a later type with its tests.
     */
    fun hasTests(folder: ProjectFolder): Boolean = folder.checkOf(this) != null

    /**
     * Whether the check builds the Swift files at the top, so that a change to them does not wait for the user because of an
     * Xcode project there, see [XcodeProject.protectMixed].
     */
    val buildsSwift: Boolean get() = false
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
    /**
     * The files that decide what the build or the tests do, as `auto_merge.extra_protected_paths` names them: Loop never
     * merges a change to one by itself, since the check would judge a change to itself. A type adds its own to
     * [ANY_PROJECT], and none that Loop's own list has. A placeholder has them too: the user sets its command later.
     */
    val protectedPaths: List<String> = ANY_PROJECT,
    /** Why a project of this type gets no auto merge, a sentence for the user, or null when it can. */
    val noAutoMerge: String? = null,
    /** Whether [protectedPaths] has the build files of a type, not only those of [ANY_PROJECT] and the scripts of a command. */
    val typeFiles: Boolean = protectedPaths.any { it !in ANY_PROJECT },
    /** The folders with an Xcode project that the check does not build, such as `ios/`, empty text for the top. */
    val unbuilt: List<String> = emptyList(),
    /** Structured `type: ios_ui_test` check, null for a `command` check or placeholder. */
    val iosUiTest: IosUiTestStarter? = null,
    /** Ready Xcode analysis used by interactive `loop init` to ask for scheme and UI test mode. */
    val iosPlan: XcodeProject.XcodePlan.Ready? = null,
    /** Optional `hooks.after_create` command (such as `xcodegen generate`). */
    val afterCreateHook: String? = null,
    /** Extra prompt paragraphs added to `WORKFLOW.md` for this check (such as `run_ui_tests` guidance). */
    val promptNotes: List<String> = emptyList(),
    /** Whether the user typed [command] in place of the one that init proposed, so the user chose what it tests. */
    val fromUser: Boolean = false,
) {
    /** True when this check runs a real command or `ios_ui_test` check (false for a failing placeholder). */
    val hasCheck: Boolean get() = command != null || iosUiTest != null

    /** Short description shown in `loop init` prompts and summaries. */
    val displaySummary: String?
        get() =
            command ?: iosUiTest?.let { ui ->
                val scope = if (ui.onlyTesting.isNotEmpty()) ", ${ui.onlyTesting.joinToString(", ")}" else ""
                "ios_ui_test ${ui.scheme} (${ui.sandboxMode.wire}$scope)"
            }

    /**
     * The check of a [command] the user typed in place of this one, for the project in [folder]. It keeps the
     * [protectedPaths] when it runs another tool: `make check` or a script often starts the tool of the type, and init
     * cannot tell. At worst, a result waits for a person. A command that uses Xcode gets no auto merge in any project.
     */
    fun typed(
        command: String,
        folder: ProjectFolder,
    ): StarterCheck {
        val known = runsTool(command)
        return StarterCheck(
            command,
            sandbox = if (known) sandbox else SandboxSetup.NONE,
            nextSteps = if (known) nextSteps else emptyList(),
            custom = !known,
            protectedPaths = protectedPaths + folder.scriptPaths(command, protectedPaths),
            noAutoMerge = noAutoMerge ?: XcodeProject.noAutoMerge(command, folder),
            typeFiles = typeFiles,
            unbuilt = unbuilt,
            fromUser = true,
        )
    }

    /** This check with the [folders] that it does not build, see [unbuilt], and their protected [paths]. */
    fun withUnbuilt(
        folders: List<String>,
        paths: List<String>,
    ): StarterCheck =
        if (folders.isEmpty()) {
            this
        } else {
            StarterCheck(
                command,
                comment,
                sandbox,
                nextSteps,
                runsTool,
                custom,
                guards,
                protectedPaths = (protectedPaths + paths).distinctBy { it.lowercase() },
                noAutoMerge = noAutoMerge,
                typeFiles = typeFiles,
                unbuilt = folders,
                iosUiTest = iosUiTest,
                iosPlan = iosPlan,
                afterCreateHook = afterCreateHook,
                promptNotes = promptNotes,
            )
        }

    /** This check with what init knows of its tool, which no type knows. Its [protectedPaths] and [noAutoMerge] stay. */
    fun withTool(
        guards: List<String>,
        sandbox: SandboxSetup = SandboxSetup.NONE,
        nextSteps: List<String> = emptyList(),
    ): StarterCheck =
        StarterCheck(
            command,
            comment,
            sandbox,
            nextSteps,
            custom = true,
            guards = guards,
            protectedPaths = protectedPaths,
            noAutoMerge = noAutoMerge,
            typeFiles = typeFiles,
            unbuilt = unbuilt,
            iosUiTest = iosUiTest,
            iosPlan = iosPlan,
            afterCreateHook = afterCreateHook,
            promptNotes = promptNotes,
            fromUser = fromUser,
        )

    companion object {
        /**
         * The [protectedPaths] of every type: the files of the task runners, `make`, `just` and `task`, and of the tools that
         * choose a version, asdf and mise. `make` reads a `GNUmakefile` before a `Makefile`.
         */
        val ANY_PROJECT =
            listOf(
                "**/Makefile",
                "**/GNUmakefile",
                "**/*.mk",
                "**/justfile",
                "**/.justfile",
                "**/Taskfile.y*ml",
                "**/Taskfile.dist.y*ml",
                "**/Dockerfile",
                "**/.tool-versions",
                "**/mise.toml",
                "**/.mise.toml",
            )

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
    /** What [readHome] holds, as its comment names it, after "the agent CLI" when that has a folder there, such as "the JDKs". */
    val readHomeNames: List<String> = emptyList(),
    /** The hosts to open. */
    val hosts: List<SandboxHost> = emptyList(),
    /**
     * The comment lines, without `#`, on a host that the tool needs and that `loop init` leaves closed: why, and how to
     * open it. When this project is known to need the host, say it in [StarterCheck.nextSteps] too.
     */
    val closedHosts: List<String> = emptyList(),
    /**
     * Whether [env] gives git a config with no name and no email. The agent gets the same config, so init also writes
     * the name and the email of the user in `sandbox.env`, for the commits of the agent.
     */
    val gitIdentity: Boolean = false,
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
            gitIdentity = gitIdentity || other.gitIdentity,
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
