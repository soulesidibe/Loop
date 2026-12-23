package loop.cli.starter

import loop.cli.InitCommandFixture
import loop.core.verify.ProtectedPaths
import org.junit.jupiter.api.BeforeEach
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createSymbolicLinkPointingTo
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import java.nio.file.attribute.PosixFilePermissions.fromString as permissions

/** The protected paths of a check command that the user types: those of the type, and the scripts the command runs. */
internal class CheckScriptsTest : InitCommandFixture() {
    @BeforeEach
    fun scripts() {
        listOf("check.sh", "lint.sh", "ci/test.sh", "ci/check.py", "scripts/all.sh", "tests/test_widget.py").forEach { script(it) }
    }

    private fun script(
        path: String,
        executable: Boolean = false,
    ): Path =
        project.resolve(path).also {
            it.parent.createDirectories()
            it.writeText("\n")
            if (executable) it.setPosixFilePermissions(permissions("rwxr-xr-x"))
        }

    private fun folder() = ProjectFolder(project, host(MAC)) { null }

    /** What a typed [command] adds to the paths of an unknown project. */
    private fun added(command: String): List<String> =
        StarterCheck.UNKNOWN.typed(command, folder()).protectedPaths - StarterCheck.UNKNOWN.protectedPaths.toSet()

    @Test
    fun `an unknown project protects the files that steer any build`() {
        assertProtects(StarterCheck.UNKNOWN, held = heldInAnyProject, free = listOf("src/main.zig", "docker/Dockerfile.md", "make.zig"))
    }

    @Test
    fun `the scripts of the repository that a typed command runs are protected`() {
        script("tools/run", executable = true)
        script("setup.js")
        val cases =
            mapOf(
                "./check.sh" to listOf("check.sh"),
                "./check.sh --fast && ./lint.sh" to listOf("check.sh", "lint.sh"),
                "./check.sh;./lint.sh" to listOf("check.sh", "lint.sh"),
                "./check.sh && ./check.sh --slow" to listOf("check.sh"),
                "bash ci/test.sh" to listOf("ci/test.sh"),
                "sh check.sh" to listOf("check.sh"),
                "/bin/bash -eu -o pipefail ci/test.sh fast" to listOf("ci/test.sh"),
                "bash -lc './check.sh && ./lint.sh'" to listOf("check.sh", "lint.sh"),
                ". ./lint.sh && zig build test" to listOf("lint.sh"),
                "python3 -u ci/check.py tests/test_widget.py" to listOf("ci/check.py"),
                "uv run python ci/check.py" to listOf("ci/check.py"),
                "uv run --locked ci/check.py" to listOf("ci/check.py"),
                "python3 -c 'import sys' && node ci/check.py" to listOf("ci/check.py"),
                "python3.12 -W ignore -X dev ci/check.py tests/test_widget.py" to listOf("ci/check.py"),
                "python3 -Wignore ci/check.py" to listOf("ci/check.py"),
                "node -r ./setup.js ci/check.py" to listOf("setup.js", "ci/check.py"),
                "node --require=./setup.js --import ./lint.sh ci/check.py" to listOf("setup.js", "lint.sh", "ci/check.py"),
                "node -r dotenv/config ci/check.py" to listOf("ci/check.py"),
                "ruby -I lib -r ./setup.js ci/check.py" to listOf("setup.js", "ci/check.py"),
                "ruby -r./setup.js ci/check.py" to listOf("setup.js", "ci/check.py"),
                "ruby -Ilib -rjson ci/check.py" to listOf("ci/check.py"),
                "php -d memory_limit=1G ci/check.py" to listOf("ci/check.py"),
                "uv run --with requests ci/check.py" to listOf("ci/check.py"),
                "bun run --preload ./setup.js ci/check.py" to listOf("setup.js", "ci/check.py"),
                "deno run -A --config lint.sh ci/check.py" to listOf("lint.sh", "ci/check.py"),
                "./tools/run ./check.sh" to listOf("tools/run"),
                "CI=1 ./check.sh > out.log 2>&1" to listOf("check.sh"),
                "cd ci && ./test.sh" to listOf("ci/test.sh"),
                "(cd ci && ./test.sh) && ./check.sh" to listOf("ci/test.sh", "check.sh"),
                "if ./check.sh; then ./lint.sh; fi" to listOf("check.sh", "lint.sh"),
                "timeout 60 ./tools/run" to listOf("tools/run"),
                "\"./check.sh\" # ./lint.sh" to listOf("check.sh"),
                "$project/check.sh" to listOf("check.sh"),
                "./ci/../check.sh" to listOf("check.sh"),
            )
        cases.forEach { (command, expected) -> assertEquals(expected, added(command), command) }
    }

    @Test
    fun `a command that runs no script of the repository adds nothing`() {
        script("everything")
        root.resolve("outside.sh").writeText("\n")
        script(".venv/bin/pytest", executable = true)
        script(".gitignore").writeText(".venv/\n")
        listOf(
            "make check",
            "npm test",
            "npm run everything",
            "zig build test",
            "check.sh",
            "./missing.sh",
            "./ci",
            "../outside.sh",
            "bash ../outside.sh",
            "$root/outside.sh",
            "/usr/bin/true",
            "~/check.sh",
            "echo ./check.sh",
            "python3 -m pytest tests/test_widget.py",
            "python3 -W ignore -m pytest tests/test_widget.py",
            "python3 -c 'import sys' tests/test_widget.py",
            "node -e 'x' tests/test_widget.py",
            "pytest tests/test_widget.py",
            "uv run pytest tests/test_widget.py",
            "dart test tests/test_widget.py",
            ".venv/bin/pytest",
            "cd missing && ./check.sh",
            "bash -c",
            "'",
            "",
        ).forEach { assertEquals(emptyList(), added(it), it) }
    }

    @Test
    fun `a script that is protected already is not added`() {
        script("mvnw")
        script("gradlew")

        assertEquals(emptyList(), added("./scripts/all.sh && ./gradlew build"))
        val maven = starterCheck("pom.xml" to "<project/>", "mvnw" to "")
        assertEquals(maven.protectedPaths, maven.typed("./mvnw verify", folder()).protectedPaths)
    }

    @Test
    fun `a link is protected with the file it leads to`() {
        project.resolve("run.sh").createSymbolicLinkPointingTo(Path.of("ci/test.sh"))
        project.resolve("away.sh").createSymbolicLinkPointingTo(root.resolve("outside.sh").also { it.writeText("\n") })

        assertEquals(listOf("run.sh", "ci/test.sh"), added("./run.sh"))
        assertEquals(listOf("away.sh"), added("./away.sh"))
    }

    @Test
    fun `the path of a script holds that file alone`() {
        val names =
            listOf(
                "check.sh",
                "check me.sh",
                "a[1].sh",
                "te*t.sh",
                "te?t.sh",
                "a**b.sh",
                " first.sh",
                "last ",
                "caf\u00e9.sh",
                "go\uD83D\uDE80.sh",
            )
        names.forEach { name ->
            script(name)
            val path = added("'./$name'").single()
            val paths = ProtectedPaths(listOf(path), ignoreCase = true)
            assertNotNull(paths.match(name), name)
            // A path with no slash is one of the top folder.
            assertNull(paths.match("ci/$name"), name)
            assertNull(paths.match("x$name"), name)
            assertNull(paths.match("${name}x"), name)
        }
        // The engine has no way to write a star or a question mark as it is, so one character of the name stays open.
        assertEquals("te?t.sh", added("'./te*t.sh'").single())
    }

    @Test
    fun `a typed command keeps the paths of the type, whatever tool it runs`() {
        val go = starterCheck("go.mod" to "module example.com/widgets\n", "check.sh" to "")

        listOf("go test -race ./...", "make check").forEach {
            assertEquals(go.protectedPaths, go.typed(it, folder()).protectedPaths, it)
        }
        // The script may run go, and go.mod is still a file of the project.
        assertEquals(go.protectedPaths + "check.sh", go.typed("./check.sh", folder()).protectedPaths)
        assertEquals(go.protectedPaths + "check.sh", go.typed("go vet ./... && ./check.sh", folder()).protectedPaths)
    }
}
