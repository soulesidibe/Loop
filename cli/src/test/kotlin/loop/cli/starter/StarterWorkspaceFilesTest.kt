package loop.cli.starter

import loop.core.delivery.AutoMerge
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * What the check of each project type leaves in a workspace outside the commit, against the files that an auto merge
 * accepts there when no CI run tested the commit. A type with an unknown file would never merge by itself.
 */
internal class StarterWorkspaceFilesTest {
    private val left: Map<ProjectType, List<String>> =
        mapOf(
            AndroidProject to listOf(".gradle/", ".kotlin/", "build/", "app/build/"),
            GradleProject to listOf(".gradle/", ".kotlin/", "build/", "lib/build/"),
            MavenProject to listOf("target/", "core/target/"),
            NodeProject to
                listOf("node_modules/", "packages/web/node_modules/", "coverage/", ".nyc_output/", ".turbo/") +
                listOf(".yarn/", ".yarn/install-state.gz", ".yarn/unplugged/", ".pnp.cjs", ".pnp.loader.mjs"),
            DenoProject to listOf("node_modules/", "vendor/", "deno.lock"),
            GoProject to emptyList(),
            RustProject to listOf("target/", "Cargo.lock"),
            PythonProject to
                listOf(".venv/", "tests/__pycache__/", ".pytest_cache/", ".hypothesis/", ".coverage", "htmlcov/") +
                listOf("build/", "widgets.egg-info/", "src/widgets.egg-info/", ".pdm-python", ".pdm-build/"),
            PhpProject to listOf("vendor/", "composer.lock", ".phpunit.cache/", ".phpunit.result.cache", "coverage/"),
            DotNetProject to
                listOf("src/Widgets/bin/", "src/Widgets/obj/", "tests/Widgets.Tests/bin/", "tests/Widgets.Tests/obj/") +
                listOf("tests/Widgets.Tests/TestResults/"),
            SwiftProject to listOf(".build/", ".swiftpm/", "Package.resolved"),
            // The confined iOS tests build in .build. A project that XcodeGen makes also has its .xcodeproj, and always waits.
            XcodeProject to listOf(".build/", "App.xcodeproj/xcuserdata/", "App.xcodeproj/project.xcworkspace/xcuserdata/"),
            RubyProject to
                listOf("Gemfile.lock", "coverage/", "log/test.log", "tmp/cache/", "tmp/storage/", "tmp/local_secret.txt") +
                listOf("db/test.sqlite3", "storage/test.sqlite3"),
            DartProject to listOf(".dart_tool/", "build/", "pubspec.lock", ".flutter-plugins", ".flutter-plugins-dependencies"),
            CMakeProject to listOf("build/", "build-loop/"),
        )

    @Test
    fun `an auto merge accepts what the check of each project type leaves`() {
        assertEquals(PROJECT_TYPES.toSet(), left.keys, "a new type names here what its check leaves")

        for ((type, entries) in left) assertEquals(emptyList(), AutoMerge.unknownUntracked(entries), "${type::class.simpleName}")
    }
}
