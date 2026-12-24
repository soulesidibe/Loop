package loop.cli.starter

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/** What `loop init` writes for a project of [DartProject]. */
internal class DartProjectTest : ProjectTypeFixture() {
    private fun dart(more: String = "") = file("pubspec.yaml", "name: widgets\ndev_dependencies:\n  test: ^1.25.6\n$more")

    private fun flutter(more: String = "") =
        file(
            "pubspec.yaml",
            "name: widgets\ndependencies:\n  flutter:\n    sdk: flutter\ndev_dependencies:\n  flutter_test:\n    sdk: flutter\n$more",
        )

    /** What starts the check under the sandbox: the home folder of the user is closed to the settings of both tools. */
    private val ownHome = """export HOME=\"${'$'}PUB_CACHE\" && """

    /** What starts the programs of a Flutter SDK without its scripts, which write in the SDK. */
    private val directDart = """dart() { \"${'$'}FLUTTER_ROOT/bin/cache/dart-sdk/bin/dart\" \"${'$'}@\"; } && """
    private val directFlutter =
        """flutter() { \"${'$'}FLUTTER_ROOT/bin/cache/dart-sdk/bin/dart\" """ +
            """--packages=\"${'$'}FLUTTER_ROOT/packages/flutter_tools/.dart_tool/package_config.json\" """ +
            """\"${'$'}FLUTTER_ROOT/bin/cache/flutter_tools.snapshot\" \"${'$'}@\"; } && """

    /** The folders that the sandbox opens for writing. */
    private fun writable() =
        checkNotNull(
            Regex("""  writable:\n((?:    - .*\n)+)""").find(sandboxBlock() + "\n"),
        ).groupValues[1].lines().filter { it.isNotBlank() }

    /** The `bin` of a Flutter SDK in [folder]. */
    private fun flutterSdk(folder: Path): Path {
        val bin = folder.resolve("bin").createDirectories()
        bin
            .resolve("internal")
            .createDirectories()
            .resolve("shared.sh")
            .writeText("")
        bin.resolve("cache").createDirectories()
        listOf("flutter", "dart").forEach { bin.resolve(it).writeText("") }
        return bin
    }

    @Test
    fun `a Dart package gets its packages from the cache first, then from pub dev`() {
        gitRepository()
        dart()
        file("test/widget_test.dart")

        assertEquals("$ownHome{ dart pub get --offline || dart pub get; } && dart test", check())

        val sandbox = sandboxBlock()
        assertContains(sandbox, "    PUB_CACHE: ~/.pub-cache-loop\n")
        assertContains(sandbox, "  writable:\n    - ~/.pub-cache-loop\n")
        assertContains(sandbox, "      - pub.dev:443")
        assertContains(sandbox, "    BOT: \"true\"\n")
        assertFalse("read_home" in sandbox, sandbox)
        assertEquals("{ dart pub get --offline || dart pub get; } && dart test", check(LINUX))
    }

    @Test
    fun `a lock file in git is enforced, and one that git ignores is not in the clone`() {
        gitRepository()
        dart()
        file("test/widget_test.dart")
        file("pubspec.lock", "packages:\n")

        assertEquals(
            "$ownHome{ dart pub get --offline --enforce-lockfile || dart pub get --enforce-lockfile; } && dart test",
            check(),
        )

        listOf("pubspec.lock", "/pubspec.lock", "*.lock").forEach {
            file(".gitignore", ".dart_tool/\n$it\n")
            assertEquals("$ownHome{ dart pub get --offline || dart pub get; } && dart test", check(), it)
        }
    }

    @Test
    fun `a project that names the Flutter SDK is tested with flutter`() {
        gitRepository()
        flutter()
        file("test/widget_test.dart")
        val command = "{ flutter pub get --offline || flutter pub get; } && flutter test"
        val bin = flutterSdk(home.resolve("development/flutter"))

        assertEquals("$ownHome$directFlutter$command", check(toolPaths = mapOf("flutter" to bin.resolve("flutter"))))

        val sandbox = sandboxBlock()
        assertContains(sandbox, "    FLUTTER_ROOT: ~/development/flutter\n")
        assertContains(sandbox, "    FLUTTER_ALREADY_LOCKED: \"true\"\n")
        assertContains(sandbox, "    FLUTTER_SUPPRESS_ANALYTICS: \"true\"\n")
        // Its small files name what the user's own flutter downloads, and from where: an agent writes none of them.
        assertEquals(listOf("    - ~/.pub-cache-loop"), writable())
        assertContains(sandbox, "    - ~/development/flutter\n")
        assertContains(sandbox, "may read: the agent CLI and Flutter.")

        assertEquals(command, check(LINUX))
    }

    @Test
    fun `the packages of the flutter tool are open in the pub cache that its SDK names, without the sign-in beside them`() {
        gitRepository()
        flutter()
        file("test/widget_test.dart")
        val bin = flutterSdk(home.resolve("development/flutter"))
        val flutter = mapOf("flutter" to bin.resolve("flutter"))
        home.resolve(".pub-cache/hosted").createDirectories()

        check(toolPaths = flutter)
        assertContains(sandboxBlock(), "    - ~/.pub-cache/hosted\n")
        assertFalse("- ~/.pub-cache\n" in sandboxBlock(), sandboxBlock())

        val cache = home.resolve("caches/pub")
        cache.resolve("hosted").createDirectories()
        bin
            .resolveSibling("packages/flutter_tools/.dart_tool")
            .createDirectories()
            .resolve("package_config.json")
            .writeText("""{ "packages": [], "pubCache": "${cache.toUri().toString().removeSuffix("/")}" }""")

        check(toolPaths = flutter)
        assertContains(sandboxBlock(), "    - ~/caches/pub/hosted\n")
        assertFalse(".pub-cache/hosted" in sandboxBlock(), sandboxBlock())
    }

    @Test
    fun `an SDK outside the home folder is opened by its real path`() {
        gitRepository()
        flutter()
        file("test/widget_test.dart")
        val bin = flutterSdk(root.toRealPath().resolve("Cask room/flutter"))
        val link = root.resolve("bin").createDirectories().resolve("flutter")
        Files.createSymbolicLink(link, bin.resolve("flutter"))

        check(toolPaths = mapOf("flutter" to link))

        assertContains(sandboxBlock(), "    FLUTTER_ROOT: \"${bin.parent}\"\n")
        assertEquals(listOf("    - ~/.pub-cache-loop"), writable())
        assertFalse("read_home" in sandboxBlock(), sandboxBlock())

        home.resolve(".pub-cache/hosted").createDirectories()
        check(toolPaths = mapOf("flutter" to link))
        assertContains(sandboxBlock(), "  read_home:\n    - ~/.pub-cache/hosted\n")
        assertContains(sandboxBlock(), "may read: the agent CLI and Flutter.")
    }

    @Test
    fun `a Dart package tested with the dart of a Flutter SDK gets the setup of that SDK`() {
        gitRepository()
        dart()
        file("test/widget_test.dart")
        val bin = flutterSdk(home.resolve("flutter"))

        assertEquals(
            "$ownHome$directDart{ dart pub get --offline || dart pub get; } && dart test",
            check(toolPaths = mapOf("dart" to bin.resolve("dart"))),
        )
        assertContains(sandboxBlock(), "    FLUTTER_ROOT: ~/flutter\n")
        assertEquals(listOf("    - ~/.pub-cache-loop"), writable())

        val sdk = home.resolve("dart-sdk/bin").createDirectories()
        home.resolve("dart-sdk/version").writeText("3.14.4\n")
        val dart = sdk.resolve("dart").also { it.writeText("") }
        assertEquals("$ownHome{ dart pub get --offline || dart pub get; } && dart test", check(toolPaths = mapOf("dart" to dart)))
        assertContains(sandboxBlock(), "  read_home:\n    - ~/dart-sdk/bin\n    - ~/dart-sdk\n")
        assertFalse("FLUTTER" in sandboxBlock(), sandboxBlock())
    }

    @Test
    fun `with no flutter on the PATH, the last lines say what is missing`() {
        gitRepository()
        flutter()
        file("test/widget_test.dart")

        assertContains(init("--yes").stdout, "flutter is not on the PATH")
        assertFalse("flutter is not on the PATH" in init("--force", "--yes", osName = LINUX).stdout)
        dart()
        assertFalse("is not on the PATH" in init("--force", "--yes").stdout)
    }

    @Test
    fun `a flutter or dart outside its SDK, as the shim of a version manager, opens no folder and is named to the user`() {
        gitRepository()
        file("test/widget_test.dart")
        val shims = home.resolve(".asdf/shims").createDirectories()
        mapOf("flutter" to ::flutter, "dart" to ::dart).forEach { (tool, project) ->
            project("")
            val shim = shims.resolve(tool).also { it.writeText("#!/usr/bin/env bash\n") }

            val result = init("--force", "--yes", toolPaths = mapOf(tool to shim))

            assertContains(result.stdout, "The $tool on the PATH is not in its SDK")
            assertFalse("read_home" in sandboxBlock(), sandboxBlock())
            assertLoads(MAC)
        }
        val outside =
            root
                .resolve("cellar/bin")
                .createDirectories()
                .resolve("dart")
                .also { it.writeText("") }
        assertFalse("is not in its SDK" in init("--force", "--yes", toolPaths = mapOf("dart" to outside)).stdout)
    }

    @Test
    fun `a project with no clear test gets the placeholder, with the reason and the sandbox setup`() {
        gitRepository()
        val noTests = "The project has no file test/**_test.dart that a package of pubspec.yaml runs."

        fun assertPlaceholder(reason: String) {
            assertContains(PLACEHOLDER, check(), message = reason)
            assertContains(written(), "# $reason")
            assertContains(sandboxBlock(), "PUB_CACHE: ~/.pub-cache-loop")
        }
        dart()
        assertPlaceholder(noTests)

        file("test/widget_test.dart")
        file("pubspec.yaml", "name: widgets\ndev_dependencies:\n  # test: ^1.25.6\n  lints: ^6.0.0\n")
        assertPlaceholder(noTests)

        project.resolve("test/widget_test.dart").deleteExisting()
        file("pubspec.yaml", "name: widgets\nworkspace:\n  - packages/a\n")
        val workspace = "dart test at the top runs no test of the packages of the workspace."
        assertPlaceholder(workspace)
        file("test/widget_test.dart")
        file("pubspec.yaml", "name: widgets\nworkspace:\n  - packages/a\ndev_dependencies:\n  test: ^1.25.6\n")
        assertPlaceholder(workspace)

        dart("  build_runner: ^2.10.0\n")
        file("test/widget_test.dart")
        file(".gitignore", "*.g.dart\n")
        assertPlaceholder("git ignores the code that build_runner writes, so a clone has none.")
        assertContains(
            written(),
            "# export HOME=\"${'$'}PUB_CACHE\" && { dart pub get --offline || dart pub get; } && dart run build_runner build && dart test\n",
        )
    }

    @Test
    fun `the example for a workspace runs the tests of a package, after one pub get at the top`() {
        gitRepository()
        val workspace = "workspace:\n  - packages/a\n"
        mapOf("dart" to ::dart, "flutter" to ::flutter).forEach { (tool, project) ->
            project(workspace)
            assertContains(PLACEHOLDER, check(LINUX), message = tool)
            assertContains(written(), "# Set the check command, with the last part once for each package, such as\n")
            assertContains(written(), "# { $tool pub get --offline || $tool pub get; } && (cd <package> && $tool test)\n")
        }
    }

    @Test
    fun `packages from GitHub are named to the user with the setting that opens it`() {
        gitRepository()
        file("test/widget_test.dart")
        mapOf(
            "  kit:\n    git:\n      url: https://github.com/acme/kit.git\n" to true,
            "  kit:\n    git: git@github.com:acme/kit.git\n" to true,
            "  kit:\n    git: https://gitlab.com/acme/kit.git\n" to false,
            "  # git: https://github.com/acme/kit.git\n" to false,
            "homepage: https://github.com/acme/widgets\nrepository: https://github.com/acme/widgets\n" to false,
        ).forEach { (more, gitHub) ->
            dart(more)
            val result = init("--force", "--yes")
            assertEquals(gitHub, "github.com" in sandboxBlock(), more)
            assertEquals(gitHub, "The Dart packages come from github.com" in result.stdout, more)
            assertLoads(MAC)
        }
    }

    @Test
    fun `a typed Dart or Flutter command keeps the sandbox setup`() {
        gitRepository()
        flutter()
        file("test/widget_test.dart")

        listOf("flutter test test/widget_test.dart", "dart test").forEach {
            init("--force", stdin = "\n$it\n")
            assertContains(written(), "run: \"$it\"")
            assertContains(sandboxBlock(), "PUB_CACHE: ~/.pub-cache-loop", message = it)
        }
        init("--force", stdin = "\nmake test\n")
        assertFalse("PUB_CACHE" in sandboxBlock(), written())
    }

    @Test
    fun `a change to what steers the build or the tests of a Dart or Flutter project holds an auto merge`() {
        val pubspec = "pubspec.yaml" to "dev_dependencies:\n  test: ^1.25.0\n"
        val check = starterCheck(pubspec, "test/widget_test.dart" to "")
        assertProtects(
            check,
            held =
                heldInAnyProject +
                    listOf(
                        "pubspec.yaml",
                        "packages/kit/pubspec.yaml",
                        "pubspec.lock",
                        "pubspec_overrides.yaml",
                        "analysis_options.yaml",
                        "dart_test.yaml",
                        "build.yaml",
                        "test/flutter_test_config.dart",
                        "ios/App.xcodeproj/project.pbxproj",
                        "ios/App.xcworkspace/contents.xcworkspacedata",
                    ),
            free =
                listOf(
                    "lib/main.dart",
                    "lib/src/build.dart",
                    "test/widget_test.dart",
                    "android/app/src/main/AndroidManifest.xml",
                    "assets/data.yaml",
                ),
        )
        assertNull(starterCheck(pubspec).also { assertEquals(check.protectedPaths, it.protectedPaths) }.command)
    }

    @Test
    fun `a Flutter project protects its ios folder and tells the user`() {
        val check =
            starterCheck(
                "pubspec.yaml" to "dependencies:\n  flutter:\n    sdk: flutter\ndev_dependencies:\n  flutter_test:\n    sdk: flutter\n",
                "test/widget_test.dart" to "",
                "ios/Runner.xcodeproj/project.pbxproj" to "",
                "ios/Runner.xcworkspace/contents.xcworkspacedata" to "",
            )
        assertContains(check.protectedPaths, "ios/")
        assertContains(AutoMergeQuestion.nextSteps(check), "The check does not build ios/, so a change there waits for you.")
    }
}
