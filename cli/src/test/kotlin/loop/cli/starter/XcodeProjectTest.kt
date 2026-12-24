package loop.cli.starter

import loop.cli.InitCommandFixture
import loop.core.verify.ProtectedPaths
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What `loop init` writes for a project of [XcodeProject]. */
internal class XcodeProjectTest : InitCommandFixture() {
    @Test
    fun `an Xcode project gets the placeholder that fails`() {
        project
            .resolve("Widgets.xcodeproj")
            .createDirectories()
            .resolve("project.pbxproj")
            .writeText("")
        gitRepository()

        init("--yes")

        val text = written()
        assertContains(text, PLACEHOLDER)
        assertContains(text, "xcodebuild test")
        assertLoads(MAC)
        // The placeholder fails, naming what to do, so a first run never passes by accident.
        val run = ProcessBuilder("sh", "-c", "echo 'set the check command' >&2; exit 1").redirectErrorStream(true).start()
        assertEquals(
            "set the check command",
            run.inputStream
                .bufferedReader()
                .readText()
                .trim(),
        )
        assertEquals(1, run.waitFor())
    }

    @Test
    fun `an Xcode project has no protected paths of its own, since it gets no auto merge`() {
        val check = starterCheck("Widgets.xcodeproj/project.pbxproj" to "")

        assertContains(check.comment.joinToString(), "xcodebuild test")
        assertEquals(emptyList(), check.protectedPaths)
    }

    private val node = "package.json" to """{"name": "app", "scripts": {"test": "jest"}}"""

    private fun protects(
        check: StarterCheck,
        file: String,
    ): Boolean = ProtectedPaths(check.protectedPaths, ignoreCase = true).match(file) != null

    @Test
    fun `an iOS folder of a monorepo is protected and named, in any type`() {
        val types =
            listOf(
                node,
                "build.gradle.kts" to "",
                "build.gradle.kts" to "plugins { id(\"com.android.application\") }\n",
                "pubspec.yaml" to "name: app\n",
                "Package.swift" to "",
            )
        val folders = listOf("ios", "mobile/ios", "apps/mobile/ios", "packages/ios", "packages/app/ios", "packages/kit/example/ios")

        for (type in types) {
            for (folder in folders) {
                val check = starterCheck(type, "$folder/App.xcodeproj/project.pbxproj" to "")
                assertTrue(protects(check, "$folder/App/View.swift"), "$type $folder")
                assertEquals(
                    listOf("The check does not build $folder/, so a change there waits for you."),
                    AutoMergeQuestion.nextSteps(check),
                    "$type $folder",
                )
            }
        }
    }

    @Test
    fun `an Xcode project of a dependency or an output adds nothing`() {
        for (folder in listOf("node_modules/kit/ios", "Pods", "Carthage/Checkouts/Kit", "vendor/kit", "DerivedData", ".cache/kit")) {
            val check = starterCheck(node, "$folder/Kit.xcodeproj/project.pbxproj" to "")
            assertEquals(emptyList(), check.unbuilt, folder)
            assertEquals(starterCheck(node).protectedPaths, check.protectedPaths, folder)
        }
    }

    @Test
    fun `a Swift package keeps its sources free beside an Xcode project at the top`() {
        val check = starterCheck("Package.swift" to "", "Widgets.xcodeproj/project.pbxproj" to "")

        assertFalse(protects(check, "Sources/Widgets/Widget.swift"))
        assertEquals(emptyList(), AutoMergeQuestion.nextSteps(check))
    }

    @Test
    fun `the last lines name the iOS folder only with auto merge, also for a typed command`() {
        files(node, "ios/App.xcodeproj/project.pbxproj" to "", "test/app.test.js" to "test('a', () => {})\n")
        gitRepository("https://github.com/acme/widgets.git")
        keychainFileExists()
        val known = "The check does not build ios/, so a change there waits for you."
        val typed = "Your check may not build ios/, so a change there waits for you."

        assertContains(init("--force", "--yes").stdout, known)
        val off = init("--force", "--yes", "--no-auto-merge").stdout
        assertFalse(known in off, off)
        val make = init("--force", stdin = "\n\nmake check\nyes\n").stdout
        assertContains(make, typed)
        assertFalse(known in make, make)
        assertContains(written(), "\"ios/\"")
    }
}
