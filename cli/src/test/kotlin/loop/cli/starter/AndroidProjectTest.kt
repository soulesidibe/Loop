package loop.cli.starter

import loop.cli.InitCommandFixture
import java.nio.file.Files
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** What `loop init` writes for a project of [AndroidProject]. */
internal class AndroidProjectTest : InitCommandFixture() {
    /** Loop-552: writes [files], each a path under the project and its text, then a git repository. */
    private fun androidProject(vararg files: Pair<String, String>) {
        project.resolve("settings.gradle.kts").writeText("rootProject.name = \"widgets\"\ninclude(\":app\")\n")
        project.resolve("build.gradle.kts").writeText("")
        files.forEach { (path, text) ->
            val file = project.resolve(path)
            file.parent.createDirectories()
            file.writeText(text)
        }
        gitRepository()
    }

    /** Loop-552: asserts the four Android parts, with [sdk] as the SDK folder written. */
    private fun assertAndroidSetup(
        sdk: String,
        text: String = written(),
    ) {
        val sandbox = sandboxBlock(text)
        assertContains(sandbox, "    ANDROID_HOME: $sdk\n")
        assertContains(sandbox, "    ANDROID_USER_HOME: ~/.android-loop\n")
        assertContains(sandbox.substringAfter("  writable:\n").substringBefore("  read_only:"), "    - ~/.android-loop\n")
        assertContains(sandbox.substringAfter("  read_home:\n"), "    - $sdk\n")
        assertContains(sandbox, "      - dl.google.com:443\n")
        assertContains("$sandbox\n", "      - maven.google.com:443\n")
        // On top of the Gradle setup.
        assertContains(sandbox, "    GRADLE_USER_HOME: ~/.gradle-loop\n")
        assertContains(sandbox, "      - repo.maven.apache.org:443\n")
        assertContains(text, """- { type: command, run: "./gradlew --no-daemon testDebugUnitTest" }""")
        assertFalse("run: \"./gradlew build\"" in text, text)
    }

    @Test
    fun `Loop-552 an Android app module gets the Android setup on top of Gradle, which loads`() {
        androidProject("app/build.gradle.kts" to "plugins {\n    id(\"com.android.application\")\n}\n")

        val result = init("--yes", env = mapOf("ANDROID_HOME" to home.resolve("Android/sdk").toString()))

        assertEquals(0, result.statusCode, result.output)
        assertAndroidSetup("~/Android/sdk")
        assertContains(result.stdout, "the check ./gradlew --no-daemon testDebugUnitTest")
        assertLoads(MAC)
    }

    @Test
    fun `Loop-552 an Android library module in Groovy, with no SDK variable, gets the default SDK folder`() {
        androidProject("lib/build.gradle" to "apply plugin: 'com.android.library'\n")

        init("--yes")

        assertAndroidSetup("~/Library/Android/sdk")
        assertLoads(MAC)
    }

    @Test
    fun `Loop-552 a version catalog alias of the Android plugin is followed, and ANDROID_SDK_ROOT outside the home is kept whole`() {
        androidProject(
            "gradle/libs.versions.toml" to
                "[versions]\nagp = \"8.7.0\"\n\n[plugins]\n" +
                "android-application = { id = \"com.android.application\", version.ref = \"agp\" }\n" +
                "kotlin-android = { id = \"org.jetbrains.kotlin.android\", version = \"2.1.0\" }\n",
            "app/build.gradle.kts" to "plugins {\n    alias(libs.plugins.android.application)\n}\n",
        )

        init("--yes", env = mapOf("ANDROID_SDK_ROOT" to "/opt/android-sdk"))

        assertAndroidSetup("/opt/android-sdk")
        assertLoads(MAC)
    }

    @Test
    fun `Loop-552 ANDROID_HOME wins over ANDROID_SDK_ROOT`() {
        androidProject("app/build.gradle.kts" to "plugins { id(\"com.android.application\") }\n")

        init("--yes", env = mapOf("ANDROID_HOME" to home.resolve("sdk-a").toString(), "ANDROID_SDK_ROOT" to "/opt/sdk-b"))

        assertAndroidSetup("~/sdk-a")
    }

    @Test
    fun `an SDK under the real folder of a home reached through a link is written from the home`() {
        val real = root.resolve("real-home").createDirectories()
        Files.createSymbolicLink(root.resolve("home"), real)
        androidProject("app/build.gradle.kts" to "plugins { id(\"com.android.application\") }\n")

        init("--yes", env = mapOf("ANDROID_HOME" to real.toRealPath().resolve("Android/sdk").toString()))

        assertAndroidSetup("~/Android/sdk")
    }

    @Test
    fun `Loop-552 an Android manifest in a module is enough`() {
        androidProject("app/src/main/AndroidManifest.xml" to "<manifest/>\n")

        init("--yes")

        assertAndroidSetup("~/Library/Android/sdk")
    }

    @Test
    fun `Loop-552 a catalog alias of another plugin keeps the plain Gradle setup`() {
        androidProject(
            "gradle/libs.versions.toml" to "[plugins]\nkotlin-jvm = { id = \"org.jetbrains.kotlin.jvm\", version = \"2.1.0\" }\n",
            "app/build.gradle.kts" to "plugins {\n    alias(libs.plugins.kotlin.jvm)\n}\n",
        )

        init("--yes")

        assertFalse("ANDROID" in written(), written())
        assertContains(written(), """- { type: command, run: "./gradlew build" }""")
    }

    @Test
    fun `Loop-552 a plain Gradle project gets the same workflow as before`() {
        androidProject("app/build.gradle.kts" to "plugins {\n    kotlin(\"jvm\")\n}\n", "app/src/main/kotlin/Main.kt" to "")

        init("--yes")

        val text = written()
        assertEquals(
            """
            |  kind: seatbelt
            |  # The sandboxed builds get a Gradle home of their own, so no agent writes ~/.gradle, which your own builds run.
            |  env:
            |    GRADLE_USER_HOME: ~/.gradle-loop
            |  writable:
            |    - ~/.gradle-loop
            |  read_only:
            |    - ~/.gradle/init.d
            |    - ~/.gradle/gradle.properties
            |    - ~/.gradle-loop/init.d
            |    - ~/.gradle-loop/init.gradle
            |    - ~/.gradle-loop/init.gradle.kts
            |    - ~/.gradle-loop/gradle.properties
            |  # Folders of your home the sandboxed processes may read: the agent CLI and the JDKs.
            |  read_home:
            |    - ~/Library/Java/JavaVirtualMachines
            |  # The hosts the sandboxed processes reach, beside the model API of the runner. Add the registries your build uses.
            |  network:
            |    allow:
            |      - repo.maven.apache.org:443
            |      - "*.gradle.org"
            """.trimMargin(),
            sandboxBlock(text),
        )
        assertContains(text, """- { type: command, run: "./gradlew build" }""")
        assertFalse("ANDROID" in text || "google" in text, text)
    }

    @Test
    fun `Loop-552 Return and the typed detected check keep the Android setup, and a typed gradlew variant does too`() {
        androidProject("app/build.gradle.kts" to "plugins { id(\"com.android.application\") }\n")

        val returned = init("--force", stdin = "\n\n").let { written() }
        val typed = init("--force", stdin = "\n./gradlew --no-daemon testDebugUnitTest\n").let { written() }
        assertEquals(returned, typed)
        assertAndroidSetup("~/Library/Android/sdk", typed)

        val variant = init("--force", stdin = "\n./gradlew build\n").let { written() }
        assertContains(variant, """- { type: command, run: "./gradlew build" }""")
        assertEquals(sandboxBlock(returned), sandboxBlock(variant))

        val other = init("--force", stdin = "\nmake check\n").let { written() }
        assertFalse("ANDROID" in other, other)
    }

    @Test
    fun `a change to what steers the build or the tests of an Android project holds an auto merge`() {
        val check = starterCheck("build.gradle.kts" to "plugins { id(\"com.android.application\") }\n")
        assertEquals("./gradlew --no-daemon testDebugUnitTest", check.command)
        assertProtects(
            check,
            held =
                heldInAnyProject +
                    listOf(
                        "buildSrc/src/main/kotlin/Conventions.kt",
                        "app/lint.xml",
                        "app/proguard-rules.pro",
                        "config/checkstyle/checkstyle.xml",
                        "core/config/pmd/rules.xml",
                        "config/codenarc/codenarc.xml",
                        "config/detekt/detekt.yml",
                        ".editorconfig",
                        "app/src/test/resources/junit-platform.properties",
                        "core/src/test/resources/kotest.properties",
                        "app/src/test/resources/testng.xml",
                        "ios/App.xcodeproj/project.pbxproj",
                        "ios/App.xcworkspace/contents.xcworkspacedata",
                    ),
            free =
                listOf(
                    "app/src/main/kotlin/widgets/Widget.kt",
                    "app/src/main/AndroidManifest.xml",
                    "app/src/main/res/layout/main.xml",
                    "core/src/test/kotlin/widgets/WidgetTest.kt",
                    "app/src/main/resources/application.properties",
                    "app/src/main/kotlin/widgets/config/Settings.kt",
                    "README.md",
                ),
        )
    }

    @Test
    fun `an Android project with an ios subfolder protects the whole ios folder and prints the warning`() {
        project.resolve("settings.gradle.kts").writeText("rootProject.name = \"widgets\"\ninclude(\":app\")\n")
        project.resolve("build.gradle.kts").writeText("")
        files(
            "app/build.gradle.kts" to "plugins { id(\"com.android.application\") }\n",
            "ios/App.xcodeproj/project.pbxproj" to "",
            "ios/App/ContentView.swift" to "",
        )
        gitRepository("https://github.com/acme/widgets.git")
        keychainFileExists()

        val result = init("--yes")

        assertEquals(0, result.statusCode, result.output)
        assertContains(written(), "\"ios/\"")
        assertContains(result.stdout, "The check does not build ios/, so a change there waits for you.")
        assertLoads(MAC)
    }

    @Test
    fun `an Android project with an Xcode project at the top protects Swift and Objective-C files`() {
        val check =
            starterCheck(
                "build.gradle.kts" to "plugins { id(\"com.android.application\") }\n",
                "App.xcodeproj/project.pbxproj" to "",
            )
        assertContains(check.protectedPaths, "**/*.swift")
        assertContains(check.protectedPaths, "**/*.m")
        assertContains(check.protectedPaths, "**/*.mm")
        assertContains(
            AutoMergeQuestion.nextSteps(check),
            "The check does not build the Xcode project at the top, so a change to a Swift, Objective-C, interface or settings file waits for you.",
        )
    }
}
