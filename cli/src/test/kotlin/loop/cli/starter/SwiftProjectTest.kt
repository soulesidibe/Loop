package loop.cli.starter

import loop.cli.InitCommandFixture
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** What `loop init` writes for a project of [SwiftProject]. */
internal class SwiftProjectTest : InitCommandFixture() {
    @Test
    fun `a Swift package on macOS turns off SwiftPM's own sandbox, which cannot start inside Loop's`() {
        project.resolve("Package.swift").writeText("// swift-tools-version:5.9\n")
        gitRepository()

        init("--yes")

        assertContains(written(), """- { type: command, run: "swift test --disable-sandbox" }""")
        assertFalse("github.com" in written(), written())
        assertLoads(MAC)
    }

    @Test
    fun `a Swift package on Linux checks with swift test`() {
        project.resolve("Package.swift").writeText("// swift-tools-version:5.9\n")
        gitRepository()

        init("--yes", osName = LINUX)

        assertContains(written(), """- { type: command, run: "swift test" }""")
        assertLoads(LINUX)
    }

    @Test
    fun `a Swift package with a GitHub dependency reads no git config of the user and says which host to open`() {
        project.resolve("Package.swift").writeText(
            "// swift-tools-version:5.9\n.package(url: \"https://github.com/apple/swift-collections.git\", from: \"1.1.0\")\n",
        )
        gitRepository()

        val result = init("--yes")

        val text = written()
        assertContains(text, """- { type: command, run: "GIT_CONFIG_GLOBAL=/dev/null swift test --disable-sandbox" }""")
        // The GitHub hosts stay off the list (decided 2026-12-20): the user opens the host, told what it costs.
        assertContains(sandboxBlock(text), "  # network: { allow: [github.com:443] }")
        assertFalse(Regex("""(?m)^\s*- github\.com""").containsMatchIn(text), text)
        assertContains(result.stdout, "The packages of Package.swift come from github.com, which the sandbox blocks.")
        assertLoads(MAC)
    }

    /** The check and whether init names github.com, for a `Package.swift` whose lines after the first are [manifest]. */
    private fun swiftCheck(manifest: String): Pair<String?, Boolean> {
        project.resolve("Package.swift").writeText("// swift-tools-version:5.9\n$manifest\n")
        val result = init("--force", "--yes")
        assertEquals(0, result.statusCode, result.output)
        assertLoads(MAC)
        val named = "github.com" in result.stdout
        assertEquals(named, "github.com" in sandboxBlock(), "the last lines and the sandbox block differ")
        return Regex("""run: "(.+)" }""").find(written())?.groupValues?.get(1) to named
    }

    @Test
    fun `only the code of a Package swift says where its packages come from`() {
        gitRepository()
        val local = "swift test --disable-sandbox"
        val remote = "GIT_CONFIG_GLOBAL=/dev/null swift test --disable-sandbox"
        val gitHub = """.package(url: "https://github.com/acme/kit.git", from: "1.0.0")"""
        val gitLab = """.package(url: "https://gitlab.com/acme/kit.git", from: "1.0.0")"""
        val cases =
            listOf(
                "// $gitHub" to (local to false),
                "/* $gitHub */" to (local to false),
                "/* one /* two */\n$gitHub\n*/" to (local to false),
                "// License: https://github.com/acme/widgets/blob/main/LICENSE" to (local to false),
                "$gitLab // was https://github.com/acme/kit.git" to (remote to false),
                """.package(url: "https://github.com.example.org/kit.git", from: "1.0.0")""" to (remote to false),
                gitHub to (remote to true),
                """.package(url: "git@github.com:acme/kit.git", from: "1.0.0")""" to (remote to true),
                "let host = \"https://github.com/acme\"\n.package(url: host + \"/kit.git\", from: \"1.0.0\")" to (remote to true),
                "let quote = \"\\\"\" // a quote\n$gitHub" to (remote to true),
                "let glob = \"Sources/*\"\n$gitHub" to (remote to true),
            )
        cases.forEach { (manifest, expected) -> assertEquals(expected, swiftCheck(manifest), manifest) }
    }

    @Test
    fun `a change to what steers the build or the tests of a Swift package holds an auto merge`() {
        val check = starterCheck("Package.swift" to "")
        assertProtects(
            check,
            held =
                heldInAnyProject +
                    listOf(
                        "Package.swift",
                        "Kit/Package.swift",
                        "Package@swift-6.0.swift",
                        "Package.resolved",
                        ".swiftpm/configuration/mirrors.json",
                        ".swift-version",
                        "ios/App.xcodeproj/project.pbxproj",
                        "ios/App.xcworkspace/contents.xcworkspacedata",
                    ),
            free =
                listOf(
                    "Sources/Widgets/Widget.swift",
                    "Sources/Widgets/Package+Name.swift",
                    "Tests/WidgetsTests/WidgetTests.swift",
                ),
        )
    }
}
