package loop.cli.starter

/**
 * A .NET project: a solution or a project file at the top. MSBuild talks to its other processes through pipes in `/tmp`,
 * which the sandbox closes, so on macOS the check keeps it to one. `dotnet test` passes when no project has tests, so then
 * the check is a placeholder.
 */
internal object DotNetProject : ProjectType {
    override fun check(folder: ProjectFolder): StarterCheck? {
        val solutions =
            folder.names
                .filter { it.endsWith(".slnx") || it.endsWith(".sln") }
                // A solution can hold C and C++ projects alone.
                .filter { PROJECT_FILE.containsMatchIn(folder.path.resolve(it).projectText()) }
                .sorted()
        val projects = folder.names.filter(::isProject).sorted()
        val builds = solutions + projects
        if (builds.isEmpty()) return null

        val target = solutions.ifEmpty { projects }.first()
        val clear = solutions.size == 1 || builds.size == 1
        val tested =
            folder
                .filesNamed { isProject(it) || it.endsWith(".props") || it.endsWith(".targets") }
                .any { TESTS.containsMatchIn(XML_COMMENT.replace(it.projectText(), "")) }
        val command = command(folder, target.takeIf { builds.size > 1 })
        return StarterCheck(
            command.takeIf { clear && tested },
            comment =
                when {
                    !clear ->
                        listOf(
                            "The top folder has several build files: ${builds.joinToString()}.",
                            "Set the check command, such as",
                            command,
                        )
                    !tested ->
                        listOf(
                            "No project here has tests, and dotnet test passes with none. Add a test project, then set the check command:",
                            command,
                        )
                    else -> emptyList()
                },
            sandbox = sandbox(folder),
            runsTool = StarterCheck.startsWith("dotnet"),
        )
    }

    private fun command(
        folder: ProjectFolder,
        target: String?,
    ): String {
        val named = target?.let { " ${shellWord(it)}" }.orEmpty()
        val one = if (folder.sandboxed) " -m:1" else ""
        val locked = folder.filesNamed { it == "packages.lock.json" }.isNotEmpty()
        return if (locked) {
            "dotnet restore$named --locked-mode$one && dotnet test$named --no-restore$one"
        } else {
            "dotnet test$named$one"
        }
    }

    private fun sandbox(folder: ProjectFolder): SandboxSetup {
        val dotnet =
            folder
                .tool("dotnet")
                ?.let(folder.host::toolFolders)
                .orEmpty()
                .distinct()
        return SandboxSetup(
            comment =
                listOf(
                    "The sandboxed processes get folders of their own for the packages and the settings of dotnet: the sandbox closes",
                    "~/.nuget, which can hold passwords of package feeds.",
                ),
            env =
                listOf(
                    SandboxVariable("NUGET_PACKAGES", "~/.nuget-loop/packages"),
                    SandboxVariable("DOTNET_CLI_HOME", "~/.dotnet-loop"),
                    SandboxVariable("DOTNET_CLI_TELEMETRY_OPTOUT", "1"),
                    SandboxVariable("DOTNET_GENERATE_ASPNET_CERTIFICATE", "false", "The first run would make one in your keychain."),
                    SandboxVariable(
                        "DOTNET_SYSTEM_NET_DISABLEIPV6",
                        "1",
                        "With IPv6 on, dotnet names 127.0.0.1 in a form the sandbox does not know, and reaches neither the proxy nor its tests.",
                    ),
                    SandboxVariable("UseSharedCompilation", "false", "No compiler server stays after a build."),
                ),
            writable = listOf("~/.nuget-loop", "~/.dotnet-loop"),
            readHome = dotnet.map(::yamlValue),
            readHomeNames = listOf(".NET").filter { dotnet.isNotEmpty() },
            hosts = listOf(SandboxHost("api.nuget.org:443")),
        )
    }

    private fun isProject(name: String): Boolean = PROJECT_FILE.containsMatchIn(name)

    private val PROJECT_FILE = Regex("""\.(?:cs|fs|vb)proj\b""")

    /** What a test project names: the SDK of the tests, or a framework that brings its own. */
    private val TESTS =
        Regex(
            """["']Microsoft\.NET\.Test\.Sdk["']|<IsTestProject>\s*true|["']MSTest\.Sdk\b|["']xunit\.v3\b|["']TUnit["']""",
            RegexOption.IGNORE_CASE,
        )
    private val XML_COMMENT = Regex("""<!--[\s\S]*?-->""")
}
