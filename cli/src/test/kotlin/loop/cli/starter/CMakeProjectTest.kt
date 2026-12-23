package loop.cli.starter

import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/** What `loop init` writes for a project of [CMakeProject]. */
internal class CMakeProjectTest : ProjectTypeFixture() {
    private fun cmake(
        lines: String = "enable_testing()",
        path: String = "CMakeLists.txt",
    ) = file(path, "cmake_minimum_required(VERSION 3.20)\nproject(widgets CXX)\n$lines\n")

    @Test
    fun `a CMake project with tests configures, builds and tests in the build folder that git ignores`() {
        gitRepository()
        cmake()

        listOf("build/", "/build", "build", "/build*/", "[Bb]uild/", "**/build/").forEach { ignored ->
            file(".gitignore", "*.o\n$ignored\n")
            assertEquals(
                "cmake -S . -B build && cmake --build build && ctest --test-dir build --output-on-failure --no-tests=error",
                check(),
                ignored,
            )
        }
        assertFalse("github.com" in written(), written())
    }

    @Test
    fun `with no ignored build folder, the check makes one that ignores itself, since a file git sees refutes a result`() {
        gitRepository()
        cmake()

        listOf("", "# build/\n", "!build/\n", "rebuild/\n", "src/build/\n").forEach { ignored ->
            file(".gitignore", ignored)
            assertEquals(
                "mkdir -p build-loop && echo '*' > build-loop/.gitignore && cmake -S . -B build-loop && " +
                    "cmake --build build-loop && ctest --test-dir build-loop --output-on-failure --no-tests=error",
                check(),
                ignored,
            )
        }
    }

    @Test
    fun `include CTest turns the tests on too, and a comment does not`() {
        gitRepository()
        cmake("include( CTest )")
        assertContains(check(), "ctest --test-dir")

        listOf(
            "# enable_testing()",
            "#[[\nenable_testing()\n]]",
            "#[=[ include(CTest) ]] ]=]",
            "message(\"enable_testing()\")",
            "",
        ).forEach {
            cmake(it)
            assertContains(PLACEHOLDER, check(), message = it)
            assertContains(written(), "# CMakeLists.txt turns no tests on, so CTest finds none.")
            assertContains(written(), "cmake --build build-loop && ctest --test-dir build-loop")
        }
    }

    @Test
    fun `the presets of the project are used when one tests on this system`() {
        gitRepository()
        cmake("")
        file(
            "CMakePresets.json",
            """
            |{"version": 6, "include": ["cmake/tests.json"], "configurePresets": [
            |  {"name": "base", "hidden": true, "binaryDir": "${'$'}{sourceDir}/out/${'$'}{presetName}"},
            |  {"name": "windows", "inherits": "base",
            |   "condition": {"type": "equals", "lhs": "${'$'}{hostSystemName}", "rhs": "Windows"}},
            |  {"name": "unix", "inherits": ["base"],
            |   "condition": {"type": "inList", "string": "${'$'}{hostSystemName}", "list": ["Linux", "Darwin"]}}
            |]}
            """.trimMargin(),
        )
        val tests =
            """
            |  {"name": "hidden", "hidden": true, "configurePreset": "unix"},
            |  {"name": "windows", "configurePreset": "windows"},
            |  {"name": "unix-tests", "inherits": "hidden"}
            """.trimMargin()
        file("cmake/tests.json", """{"version": 6, "testPresets": [$tests]}""")
        assertEquals(
            "cmake --preset unix && cmake --build out/unix && ctest --preset unix-tests --output-on-failure --no-tests=error",
            check(),
        )

        val builds = """[{"name": "win", "configurePreset": "windows"}, {"name": "unix-debug", "configurePreset": "unix"}]"""
        file("cmake/tests.json", """{"version": 6, "buildPresets": $builds, "testPresets": [$tests]}""")
        assertEquals(
            "cmake --preset unix && cmake --build --preset unix-debug && ctest --preset unix-tests --output-on-failure --no-tests=error",
            check(),
        )
    }

    @Test
    fun `presets that cannot test here leave the plain commands`() {
        gitRepository()
        cmake()
        val configure = """[{"name": "a b", "binaryDir": "${'$'}{sourceDir}/out"}, {"name": "no-folder"}, {"name": "env", "binaryDir": "${'$'}env{OUT}"},
            {"name": "loop", "inherits": "loop", "binaryDir": "x", "condition": {"type": "matches", "string": "a", "regex": "a"}}]"""
        listOf(
            "{ not json",
            "[]",
            """{"version": 3, "configurePresets": $configure}""",
            """{"version": 3, "configurePresets": $configure, "testPresets": [{"name": "none", "configurePreset": "missing"}]}""",
            """{"version": 3, "configurePresets": $configure, "testPresets": [{"name": "t", "configurePreset": "no-folder"}]}""",
            """{"version": 3, "configurePresets": $configure, "testPresets": [{"name": "t", "configurePreset": "env"}]}""",
            """{"version": 3, "configurePresets": $configure, "testPresets": [{"name": "t", "configurePreset": "loop"}]}""",
            """{"version": 3, "include": ["CMakePresets.json", "../out.json", "gone.json"]}""",
        ).forEach {
            file("CMakePresets.json", it)
            assertContains(check(), "cmake -S . -B build-loop", message = it)
        }

        file(
            "CMakePresets.json",
            """{"version": 3, "configurePresets": $configure, "testPresets": [{"name": "it's", "configurePreset": "a b"}]}""",
        )
        assertContains(check(), """cmake --preset 'a b' && cmake --build out && ctest --preset 'it'\\''s' --output""")
    }

    @Test
    fun `a dependency from GitHub is named to the user with the setting that opens its hosts`() {
        gitRepository()
        cmake("enable_testing()\nadd_subdirectory(test)")
        cmake("FetchContent_Declare(g GIT_REPOSITORY https://github.com/google/googletest.git GIT_TAG v1.17.0)", "test/CMakeLists.txt")

        val result = init("--yes")

        val text = written()
        assertContains(text, "run: \"export GIT_CONFIG_GLOBAL=/dev/null && mkdir -p build-loop")
        assertContains(sandboxBlock(text), "  # network: { allow: [github.com:443] }")
        assertFalse(Regex("""(?m)^\s*- github\.com""").containsMatchIn(text), text)
        assertContains(result.stdout, "The CMake dependencies come from github.com, which the sandbox blocks.")
        assertLoads(MAC)
    }

    @Test
    fun `only a dependency from GitHub names it`() {
        gitRepository()
        val git = "github.com:443] }"
        val archives = "github.com:443, codeload.github.com:443, release-assets.githubusercontent.com:443] }"
        mapOf(
            "project(w HOMEPAGE_URL \"https://github.com/acme/w\")" to null,
            "# GIT_REPOSITORY https://github.com/acme/w" to null,
            "FetchContent_Declare(g GIT_REPOSITORY https://gitlab.com/acme/w.git)" to null,
            "FetchContent_Declare(g GIT_REPOSITORY \"git@github.com:acme/w.git\")" to git,
            "CPMAddPackage(\"gh:fmtlib/fmt#12.1.0\")" to git,
            "CPMAddPackage(NAME fmt GITHUB_REPOSITORY fmtlib/fmt)" to git,
            "FetchContent_Declare(g URL https://github.com/google/googletest/archive/v1.17.0.zip)" to archives,
        ).forEach { (line, hosts) ->
            cmake("enable_testing()\n$line")
            val result = init("--force", "--yes")
            assertEquals(hosts != null, "github.com" in sandboxBlock(), line)
            assertEquals(hosts != null, "come from github.com" in result.stdout, line)
            if (hosts != null) assertContains(sandboxBlock() + "\n", "  # network: { allow: [$hosts\n", message = line)
            assertLoads(MAC)
        }
    }

    @Test
    fun `vcpkg and Conan build outside the project, so they get the placeholder`() {
        gitRepository()
        cmake()
        mapOf("vcpkg.json" to "vcpkg", "conanfile.txt" to "Conan", "conanfile.py" to "Conan").forEach { (name, tool) ->
            file(name, "{}\n")
            assertContains(PLACEHOLDER, check(), message = name)
            assertContains(written(), "The dependencies come from $tool")
            project.resolve(name).toFile().delete()
        }
    }

    @Test
    fun `a cmake under the home folder opens its own files alone`() {
        gitRepository()
        cmake()
        val bin = home.resolve(".local/bin").createDirectories()
        home.resolve(".local/share/cmake-4.5/Modules").createDirectories()
        home.resolve(".local/share/secrets").createDirectories()
        val cmake: Path = bin.resolve("cmake").also { it.writeText("") }

        init("--yes", toolPaths = mapOf("cmake" to cmake))

        assertContains(sandboxBlock(), "  read_home:\n    - ~/.local/bin\n    - ~/.local/share/cmake-4.5\n")
        assertContains(sandboxBlock(), "may read: the agent CLI and CMake.")
        assertLoads(MAC)
    }

    @Test
    fun `on Linux the check is the same with no sandbox part`() {
        gitRepository()
        cmake("enable_testing()\nFetchContent_Declare(g GIT_REPOSITORY https://github.com/google/googletest.git)")
        file(".gitignore", "build/\n")

        assertEquals(
            "cmake -S . -B build && cmake --build build && ctest --test-dir build --output-on-failure --no-tests=error",
            check(LINUX),
        )
        assertFalse("github.com" in written(), written())
    }

    @Test
    fun `a typed CMake command keeps the sandbox setup`() {
        gitRepository()
        cmake("enable_testing()\nCPMAddPackage(\"gh:fmtlib/fmt#12.1.0\")")

        init("--force", stdin = "\ncmake --workflow --preset ci\n")
        assertContains(written(), "run: \"cmake --workflow --preset ci\"")
        assertContains(sandboxBlock(), "github.com:443")

        init("--force", stdin = "\nmake test\n")
        assertFalse("github.com" in sandboxBlock(), written())
    }

    @Test
    fun `Meson, Make and Autotools projects have no type of their own`() {
        gitRepository()
        listOf("meson.build", "Makefile", "configure.ac").forEach { file(it, "\n") }

        assertContains(PLACEHOLDER, check())
        assertFalse("cmake" in written(), written())
    }

    @Test
    fun `a change to what steers the build or the tests of a CMake project holds an auto merge`() {
        val check = starterCheck("CMakeLists.txt" to "enable_testing()\n")
        assertProtects(
            check,
            held =
                heldInAnyProject +
                    listOf(
                        "CMakeLists.txt",
                        "src/CMakeLists.txt",
                        "cmake/Warnings.cmake",
                        "cmake/CTestCustom.cmake.in",
                        "CMakePresets.json",
                        "cmake/linux-presets.json",
                        "vcpkg.json",
                        "vcpkg-configuration.json",
                        "conanfile.txt",
                        "conanfile.py",
                        "conan.lock",
                    ),
            free =
                listOf(
                    "src/widget.cpp",
                    "include/widgets/widget.h",
                    "tests/widget_test.cpp",
                    "src/cmake.cpp",
                    "data/words.txt",
                    "data/settings.json",
                ),
        )
        assertNull(starterCheck("CMakeLists.txt" to "").also { assertEquals(check.protectedPaths, it.protectedPaths) }.command)
    }
}
