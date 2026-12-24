package loop.cli.starter

import loop.cli.InitCommand
import java.net.URI
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.name
import kotlin.io.path.readText

/**
 * A Dart package or a Flutter project. The packages come from the cache first, since a check after an attempt has no
 * network. Both tools stop when they cannot write their settings in the home folder, which the sandbox closes, so the
 * check gives them the pub cache as their home. Git then finds no `~/.gitconfig` that it cannot read either.
 *
 * No folder of a Flutter SDK is ever writable: its small files name what the user's own `flutter` downloads next, and from
 * where, so an agent could choose both. The scripts `bin/flutter` and `bin/dart` write those files at every start, so the
 * check starts the programs behind them.
 */
internal object DartProject : ProjectType {
    override fun check(folder: ProjectFolder): StarterCheck? {
        if (PUBSPEC !in folder.names) return null
        val pubspec =
            folder
                .text(PUBSPEC)
                .orEmpty()
                .lines()
                .joinToString("\n") { COMMENT.replace(it, "") }
        val flutter = FLUTTER_SDK.containsMatchIn(pubspec)
        val tool = if (flutter) "flutter" else "dart"
        val found = folder.tool(tool)?.let { Sdk(folder, it) }
        val sdk = found?.takeIf { it.known }
        val closed = GitHubClosed("The Dart packages").takeIf { GITHUB_PACKAGE.containsMatchIn(pubspec) }

        val lock = if (folder.inClone("pubspec.lock")) " --enforce-lockfile" else ""
        val get = "{ $tool pub get --offline$lock || $tool pub get$lock; }"
        val home = "export HOME=\"\$PUB_CACHE\"".takeIf { folder.sandboxed }
        val generated = BUILD_RUNNER.containsMatchIn(pubspec) && folder.ignored().any(GENERATED::matches)
        val generate = "dart run build_runner build".takeIf { generated }
        val direct = listOfNotNull(tool, "dart".takeIf { generated }).distinct().map(DIRECT::getValue).takeIf { sdk?.direct == true }
        val workspace = WORKSPACE.containsMatchIn(pubspec)
        // Both tools run the tests of the folder they start in. One pub get at the top is for all the packages.
        val test = if (workspace) "(cd <package> && $tool test)" else "$tool test"
        val command = (listOfNotNull(home) + direct.orEmpty() + listOfNotNull(get, generate, test)).joinToString(" && ")

        val tested =
            TEST_PACKAGE.containsMatchIn(pubspec) &&
                "test" in folder.names &&
                folder.filesNamed { it.endsWith("_test.dart") }.any { it.startsWith(folder.path.resolve("test")) }
        val reason =
            when {
                workspace -> "$tool test at the top runs no test of the packages of the workspace."
                !tested -> "The project has no file test/**_test.dart that a package of $PUBSPEC runs."
                generated -> "git ignores the code that build_runner writes, so a clone has none."
                else -> null
            }
        return XcodeProject.protectMixed(
            StarterCheck(
                command.takeIf { reason == null },
                comment = if (reason == null) emptyList() else listOf(reason, if (workspace) SET_FOR_EACH else SET, command),
                sandbox = SANDBOX + (sdk?.sandbox() ?: SandboxSetup()) + (closed?.setup ?: SandboxSetup()),
                nextSteps =
                    if (folder.sandboxed) {
                        listOfNotNull(
                            NO_FLUTTER.takeIf { flutter && found == null },
                            notInSdk(tool).takeIf { found != null && sdk == null },
                            closed?.step,
                        )
                    } else {
                        emptyList()
                    },
                runsTool = StarterCheck.uses("dart", "flutter"),
                protectedPaths = PROTECTED,
            ),
            folder,
        )
    }

    private val SANDBOX =
        SandboxSetup(
            comment =
                listOf("The sandboxed processes get a pub cache of their own: the sandbox closes ~/.pub-cache, whose tools you run."),
            env =
                listOf(
                    SandboxVariable("PUB_CACHE", "~/.pub-cache-loop"),
                    SandboxVariable("BOT", "true", "Dart and Flutter send no analytics for a bot."),
                ),
            writable = listOf("~/.pub-cache-loop"),
            hosts = listOf(SandboxHost("pub.dev:443")),
        )

    /** The SDK of the `flutter` or `dart` found: a Flutter SDK, whose root is known, or one of Dart alone. */
    private class Sdk(
        private val folder: ProjectFolder,
        private val tool: Path,
    ) {
        private val root: Path? = runCatching { tool.toRealPath().parent.parent }.getOrNull()

        /** Whether this is a Flutter SDK, whose programs the sandboxed check starts without their scripts. */
        val direct: Boolean = folder.sandboxed && root?.resolve("bin/internal/shared.sh")?.exists() == true

        /**
         * Whether the folders to open are known. They are not for the shim of a version manager, which starts a tool that is
         * elsewhere. A `dart` outside the home folder needs none.
         */
        val known: Boolean =
            direct ||
                tool.name == "dart" &&
                (folder.host.installFolder(tool, "version") != null || folder.host.toolFolders(tool).isEmpty())

        fun sandbox(): SandboxSetup {
            val host = folder.host
            if (!direct || root == null) {
                val folders = (host.toolFolders(tool) + listOfNotNull(host.installFolder(tool, "version"))).distinct().map(::yamlValue)
                return SandboxSetup(readHome = folders, readHomeNames = listOf("Dart").filter { folders.isNotEmpty() })
            }
            val home = host.underHome(root)
            val flutter = tool.name == "flutter"
            val folders = listOfNotNull(home, if (flutter) ownPackages(root) else null).map(::yamlValue)
            return SandboxSetup(
                comment =
                    listOf(
                        "bin/flutter and bin/dart of the Flutter SDK write in it at every start, which the sandbox denies: an agent could",
                        "change what your own flutter downloads. So the check starts the programs behind them. An agent must do the same.",
                    ),
                env =
                    listOfNotNull(
                        SandboxVariable("FLUTTER_ROOT", home ?: "$root"),
                        SandboxVariable("FLUTTER_ALREADY_LOCKED", "true", "Flutter writes no lock file in its SDK.").takeIf { flutter },
                        SandboxVariable("FLUTTER_SUPPRESS_ANALYTICS", "true").takeIf { flutter },
                    ),
                readHome = folders,
                readHomeNames = listOf("Flutter").filter { folders.isNotEmpty() },
            )
        }

        /**
         * The packages of the `flutter` tool itself, in the pub cache of the user. Flutter looks for them at every start,
         * and repairs its SDK when it finds none. Only `hosted`: an old pub keeps its sign-in beside it.
         */
        private fun ownPackages(root: Path): String? {
            val config = runCatching { root.resolve("packages/flutter_tools/.dart_tool/package_config.json").readText() }.getOrNull()
            val cache = config?.let(PUB_CACHE::find)?.let { runCatching { Path.of(URI(it.groupValues[1])) }.getOrNull() }
            return (cache ?: folder.host.home.resolve(".pub-cache")).resolve("hosted").takeIf { it.exists() }?.let(folder.host::underHome)
        }

        private companion object {
            val PUB_CACHE = Regex(""""pubCache":\s*"(file:[^"]+)"""")
        }
    }

    /** What steers the build and the tests. `flutter test` runs each test file through `flutter_test_config.dart`. */
    private val PROTECTED =
        StarterCheck.ANY_PROJECT +
            listOf(
                "**/pubspec.yaml",
                "**/pubspec.lock",
                "**/pubspec_overrides.yaml",
                "**/analysis_options.yaml",
                "**/dart_test.yaml",
                "**/flutter_test_config.dart",
                "**/build.yaml",
            ) + XcodeProject.FILES

    private const val PUBSPEC = "pubspec.yaml"
    private const val SET = "Set the check command, such as"
    private const val SET_FOR_EACH = "Set the check command, with the last part once for each package, such as"

    /** What `loop init` says of a [tool] that is a shim or another script, so that its SDK is not known. */
    private fun notInSdk(tool: String) =
        "The $tool on the PATH is not in its SDK, so ${InitCommand.WORKFLOW} opens no folder of the SDK. " +
            "Put the bin folder of the SDK first on the PATH, then run loop init --force."

    private const val NO_FLUTTER =
        "flutter is not on the PATH, so ${InitCommand.WORKFLOW} opens no folder of its SDK. Put it there, then run loop init --force."

    /** The programs behind `bin/flutter` and `bin/dart` of a Flutter SDK, as shell functions of the same names. */
    private val DIRECT =
        mapOf(
            "flutter" to
                "flutter() { \"\$FLUTTER_ROOT/bin/cache/dart-sdk/bin/dart\" " +
                "--packages=\"\$FLUTTER_ROOT/packages/flutter_tools/.dart_tool/package_config.json\" " +
                "\"\$FLUTTER_ROOT/bin/cache/flutter_tools.snapshot\" \"\$@\"; }",
            "dart" to "dart() { \"\$FLUTTER_ROOT/bin/cache/dart-sdk/bin/dart\" \"\$@\"; }",
        )

    /** A YAML comment, at the start of a line or after a space. */
    private val COMMENT = Regex("""(?:^|\s)#.*""")

    private val FLUTTER_SDK = Regex("""(?m)^\s+sdk:\s*["']?flutter["']?\s*$""")
    private val TEST_PACKAGE = Regex("""(?m)^\s+(?:test|flutter_test):""")
    private val BUILD_RUNNER = Regex("""(?m)^\s+build_runner:""")
    private val WORKSPACE = Regex("""(?m)^workspace:""")
    private val GITHUB_PACKAGE = Regex("""(?m)^\s+(?:git|url):\s*\S*\bgithub\.com[/:]""")

    /** A line of `.gitignore` for the code of a generator, such as `*.g.dart`. */
    private val GENERATED = Regex("""(?:\*\*/|/)?\*\.(?:g|freezed|config|gr)\.dart""")
}
