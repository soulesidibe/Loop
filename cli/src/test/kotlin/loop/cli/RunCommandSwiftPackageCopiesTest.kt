package loop.cli

import loop.api.IsolatedGit
import loop.core.verify.WorkspaceGit
import loop.core.workspace.GitHubPackageFetch
import loop.core.workspace.SwiftPackageCopies
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The Swift package copies `loop run` gives the orchestrator mirror pinned GitHub packages into
 * `~/.loop-tools/packages` using the host's fetch, by default [GitHubPackageFetch].
 */
class RunCommandSwiftPackageCopiesTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `a host mirrors Swift packages with GitHubPackageFetch by default`() {
        val host = Host(env = mapOf("HOME" to root.toString()), null, "/unused")

        assertIs<GitHubPackageFetch>(host.swiftPackageFetch)
    }

    @Test
    fun `swiftPackageCopiesOf mirrors into home loop-tools packages with the host fetch`() {
        val home = root.resolve("home").createDirectories()
        val upstream = root.resolve("upstream").createDirectories()
        runGit(upstream, "init", "-q", "-b", "main")
        runGit(upstream, "config", "user.name", "Probe")
        runGit(upstream, "config", "user.email", "probe@example.com")
        upstream.resolve("README.md").writeText("kit\n")
        runGit(upstream, "add", ".")
        runGit(upstream, "commit", "-q", "-m", "init")
        val sha = runGit(upstream, "rev-parse", "HEAD").trim()

        val project = root.resolve("project").createDirectories()
        runGit(project, "init", "-q", "-b", "main")
        runGit(project, "config", "user.name", "Probe")
        runGit(project, "config", "user.email", "probe@example.com")
        project.resolve("Package.resolved").writeText(
            """{"pins":[{"identity":"kit","kind":"remoteSourceControl","location":"https://github.com/acme/kit.git","state":{"revision":"$sha","version":"1.0.0"}}],"version":2}""",
        )
        runGit(project, "add", ".")
        runGit(project, "commit", "-q", "-m", "init")

        val calls = mutableListOf<String>()
        val host =
            Host(
                env = mapOf("HOME" to home.toString()),
                launcherProperty = null,
                userHome = "/unused",
                swiftPackageFetch = { pin, bareRepo ->
                    calls += pin.canonicalUrl
                    runGit(bareRepo, "--git-dir", bareRepo.toString(), "fetch", "-q", upstream.toString(), "+refs/heads/*:refs/heads/*")
                },
            )

        val prepared = assertNotNull(swiftPackageCopiesOf(host).prepare(project, "main", WorkspaceGit(IsolatedGit.env())))

        assertEquals(listOf("https://github.com/acme/kit"), calls)
        assertEquals(SwiftPackageCopies.Outcome.FETCHED, prepared.copies.single().outcome)
        val packagesDir = SwiftPackageCopies.packagesDir(home)
        assertTrue(packagesDir.resolve("github.com/acme/kit.git/HEAD").exists())
        assertTrue(SwiftPackageCopies.gitConfig(packagesDir).exists())
    }

    private fun runGit(
        dir: Path,
        vararg args: String,
    ): String {
        val pb = ProcessBuilder(listOf("git") + args.toList()).directory(dir.toFile()).redirectErrorStream(true)
        pb.environment().apply {
            keys.removeIf { it.startsWith("GIT_") }
            put("GIT_TERMINAL_PROMPT", "0")
            put("GIT_CONFIG_NOSYSTEM", "1")
            put("GIT_CONFIG_GLOBAL", "/dev/null")
        }
        val process = pb.start()
        val out = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${args.joinToString(" ")} failed: $out" }
        return out
    }
}
