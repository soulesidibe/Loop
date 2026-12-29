package loop.cli.starter

import java.nio.file.Path
import kotlin.io.path.isRegularFile
import kotlin.io.path.name

/**
 * A .NET project: a solution or a project file at the top. MSBuild talks to its other processes through sockets in `/tmp`,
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
        // dotnet stops when it sees several build files here, also those of another language, such as C++.
        val seen = folder.names.count { BUILD_FILE.matches(it) && folder.path.resolve(it).isRegularFile() }
        val testMarks = testMarks(folder)
        val platform = folder.text("global.json")?.let(TESTING_PLATFORM::containsMatchIn) == true
        val testProject = testMarks.filter { isProject(it.name) }.minOrNull()?.let { "${folder.path.relativize(it)}" }
        val command = command(folder, target.takeIf { seen > 1 }, platform, testProject)
        return StarterCheck(
            command.takeIf { clear && testMarks.isNotEmpty() && !(platform && folder.sandboxed) },
            comment =
                when {
                    !clear ->
                        listOf(
                            "The top folder has several build files: ${builds.joinToString()}.",
                            "Set the check command, such as",
                            command,
                        )
                    testMarks.isEmpty() ->
                        listOf(
                            "No project here has tests, and dotnet test passes with none. Add a test project, then set the check command:",
                            command,
                        )
                    platform && folder.sandboxed ->
                        listOf(
                            "With Microsoft.Testing.Platform, dotnet test needs a socket in /tmp, which the sandbox closes. Run each test",
                            "project instead, and add the new ones here. Set the check command, such as",
                            command,
                        )
                    else -> emptyList()
                },
            sandbox = sandbox(folder),
            runsTool = StarterCheck.startsWith("dotnet"),
            protectedPaths = PROTECTED,
        )
    }

    override fun hasTests(folder: ProjectFolder): Boolean = folder.checkOf(this) != null && testMarks(folder).isNotEmpty()

    /** The files that make a project one with tests. */
    private fun testMarks(folder: ProjectFolder): List<Path> =
        folder
            .filesNamed { isProject(it) || it.endsWith(".props") || it.endsWith(".targets") }
            .filter { TESTS.containsMatchIn(XML_COMMENT.replace(it.projectText(), "")) }

    private fun command(
        folder: ProjectFolder,
        target: String?,
        platform: Boolean,
        testProject: String?,
    ): String {
        val named = target?.let { " ${shellWord(it)}" }.orEmpty()
        val one = if (folder.sandboxed) " -m:1" else ""
        val locked = folder.filesNamed { it == "packages.lock.json" }.any(folder::inClone)
        val restore = "dotnet restore$named --locked-mode$one".takeIf { locked }
        val noRestore = if (locked) " --no-restore" else ""
        val testCommand =
            when {
                platform && folder.sandboxed -> {
                    val project = testProject?.let(::shellWord) ?: "<test project>"
                    "dotnet build$named$noRestore$one && dotnet run --no-build --project $project"
                }
                platform && target != null -> "dotnet test ${if (isProject(target)) "--project" else "--solution"}$named$noRestore"
                else -> "dotnet test$named$noRestore$one"
            }
        return listOfNotNull(restore, testCommand).joinToString(" && ")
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

    /** What steers the build and the tests. MSBuild adds the options of `Directory.Build.rsp` to each of its commands. */
    private val PROTECTED =
        StarterCheck.ANY_PROJECT +
            listOf(
                "**/*.sln",
                "**/*.slnx",
                "**/*.csproj",
                "**/*.fsproj",
                "**/*.vbproj",
                "**/*.props",
                "**/*.targets",
                "**/Directory.Build.rsp",
                "**/global.json",
                "**/nuget.config",
                "**/packages.lock.json",
                "**/*.runsettings",
                // How severe each finding of the compiler is.
                "**/.editorconfig",
                "**/.globalconfig",
            )

    private fun isProject(name: String): Boolean = PROJECT_NAME.matches(name)

    /** A project file, but not what an editor keeps beside it, as `Widgets.csproj.user`. */
    private val PROJECT_NAME = Regex(""".+\.(?:cs|fs|vb)proj""")

    /** What dotnet looks for in a folder when the command names no target. */
    private val BUILD_FILE = Regex(""".+\.(?:slnx?|\w*proj)""")

    /** A project file that a solution names. */
    private val PROJECT_FILE = Regex("""\.(?:cs|fs|vb)proj\b""")

    /** What a test project names: the SDK of the tests, or a framework that brings its own. */
    private val TESTS =
        Regex(
            """["']Microsoft\.NET\.Test\.Sdk["']|<IsTestProject>\s*true|["']MSTest\.Sdk\b|["']xunit\.v3\b|["']TUnit["']""",
            RegexOption.IGNORE_CASE,
        )

    /** The test runner of `global.json`. */
    private val TESTING_PLATFORM = Regex(""""runner"\s*:\s*"Microsoft\.Testing\.Platform"""")
    private val XML_COMMENT = Regex("""<!--[\s\S]*?-->""")
}
