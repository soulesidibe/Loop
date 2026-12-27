package loop.cli

import com.github.ajalt.clikt.testing.CliktCommandTestResult
import com.github.ajalt.clikt.testing.test
import loop.core.secrets.KeychainSecrets
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * op-07: `loop github-app create` end to end, with a fake GitHub and a browser that follows the page over a real socket:
 * the App made where the repository is, its key stored in Loop's keychain file on macOS or a file of mode 0600
 * elsewhere, the lines to write, and every refusal made before the browser opens.
 */
class GitHubAppCreateCommandTest {
    @TempDir
    lateinit var root: Path

    private var loopHomeName = "loop-home"
    private val loopHome by lazy { root.resolve(loopHomeName) }
    private val project by lazy { root.resolve("project").createDirectories() }
    private val keychainFile by lazy { root.resolve("keychains/loop.keychain-db") }

    private val github = FakeGitHubApp()

    private fun workflow(provider: String): Path =
        project.resolve("WORKFLOW.md").also {
            it.writeText("---\ntracker:\n  kind: github\n  provider:\n$provider---\nPrompt\n")
        }

    private fun host(osName: String): Host {
        val env = mapOf("LOOP_HOME" to loopHome.toString(), "HOME" to root.toString())
        return Host(
            env = env,
            launcherProperty = null,
            userHome = root.toString(),
            workingDir = project,
            keychain = KeychainSecrets(security = FakeSecurity.write(root.resolve("fake")), env = env, file = keychainFile),
            osName = osName,
        )
    }

    private fun create(
        vararg args: String,
        osName: String = "Linux",
        browse: (String) -> Boolean = github.browser,
        timeout: Duration = 20.seconds,
    ): CliktCommandTestResult =
        GitHubAppCreateCommand(host(osName), github.transport, browse, timeout).test(args.toList()).also { github.awaitBrowser() }

    @Test
    fun `op-07 on Linux the App is made, its key saved on one line to a file only its owner reads, and the lines to write are printed`() {
        workflow("    repo: octocat/widgets\n    token: \$GITHUB_TOKEN\n")

        val result = create("--name", "loop-octocat")

        assertEquals(0, result.statusCode, result.stderr)
        val file = loopHome.resolve("github-apps/loop-octocat.pem")
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file.parent)))
        assertEquals(1, file.readText().lines().count { it.isNotEmpty() })
        assertFalse("-----" in file.readText())
        assertContains(result.stdout, "Made the GitHub App loop-octocat, owned by octocat: https://github.com/apps/loop-octocat")
        assertContains(result.stdout, "  export LOOP_GITHUB_APP_KEY=\"$(cat \"$file\")\"")
        assertContains(result.stdout, "  app_client_id: Iv23liExample\n  app_private_key: \$LOOP_GITHUB_APP_KEY")
        assertContains(result.stdout, "  approvers: [octocat]")
        assertContains(result.stdout, "still sets tracker.provider.token. Remove it")
        assertContains(result.stdout, "has no channel.approvers yet.")
        assertEquals(302, github.callbackStatus)
        assertEquals("https://github.com/apps/loop-octocat/installations/new", github.callbackLocation)
        assertContains(github.formPage, "action=\"https://github.com/settings/apps/new?state=")
        assertContains(github.formPage, "&quot;name&quot;:&quot;loop-octocat&quot;")
        assertFalse(listOf("cs-not-kept", "ws-not-kept", "a1b2c3").any { it in result.stdout + result.stderr }, result.stdout)
        assertEquals(
            listOf("GET https://api.github.com/users/octocat", "POST https://api.github.com/app-manifests/a1b2c3/conversions"),
            github.asked,
        )
    }

    @Test
    fun `Loop-645 the output in a pipe stays as it was before it had a layout`() {
        workflow("    repo: octocat/widgets\n    token: \$GITHUB_TOKEN\n")
        PipedOutput.assertSame("github-app-create-linux", create(), root)
        PipedOutput.assertSame("github-app-create-mac", create(osName = "Mac OS X"), root)

        workflow("    repo: acme/widgets\n")
        github.appOwner = "acme"
        PipedOutput.assertSame("github-app-create-organization", create(), root)
        PipedOutput.assertSame("github-app-create-no-browser", create("--no-browser", timeout = 50.milliseconds), root)
        github.appOwner = "mallory"
        PipedOutput.assertSame("github-app-create-refused", create(), root)
    }

    @Test
    fun `op-07 on macOS the key goes to Loop's keychain file, read back as the App's key`() {
        workflow("    repo: octocat/widgets\n")

        val result = create(osName = "Mac OS X")

        assertEquals(0, result.statusCode, result.stderr)
        assertContains(result.stdout, "as github-app-loop-octocat.")
        assertContains(result.stdout, "  app_private_key: keychain:github-app-loop-octocat")
        val stored = host("Mac OS X").keychain.read("github-app-loop-octocat").getOrThrow()
        assertEquals(
            loop.tracker.github.GitHubAppKey
                .parse(github.pem),
            loop.tracker.github.GitHubAppKey
                .parse(stored),
        )
        // Loop-641: the note says where the key is, and never holds it.
        val note = Files.list(loopHome.resolve("github-apps")).use { it.toList() }.single()
        assertEquals("loop-octocat.json", note.fileName.toString())
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(note)))
        assertEquals(
            """{"slug":"loop-octocat","client_id":"Iv23liExample","owner":"octocat","keychain_service":"github-app-loop-octocat"}""" + "\n",
            note.readText(),
        )
    }

    @Test
    fun `op-07 an organization's repository gets the App made in the organization`() {
        workflow("    repo: acme/widgets\n")
        github.appOwner = "acme"

        val result = create()

        assertEquals(0, result.statusCode, result.stderr)
        assertContains(result.stdout, "acme is an organization, so the App is made in it.")
        assertContains(github.formPage, "action=\"https://github.com/organizations/acme/settings/apps/new?state=")
        assertContains(result.stdout, "  approvers: [your-login]")
    }

    @Test
    fun `op-07 an App of another owner or with other permissions is refused, and its key is not kept`() {
        workflow("    repo: octocat/widgets\n")
        github.appOwner = "mallory"
        github.permissions = mapOf("contents" to "write", "administration" to "write")

        val result = create()

        assertEquals(1, result.statusCode)
        assertContains(result.stderr, "is not the one Loop asked for: it belongs to mallory, not to octocat")
        assertContains(result.stderr, "its permissions are contents write, administration write")
        assertEquals(200, github.callbackStatus)
        assertEquals(emptyList(), Files.list(loopHome.resolve("github-apps")).use { it.toList() }, "the folder was checked, no key kept")
    }

    @Test
    fun `op-07 refusals come before the browser opens`() {
        val refusals =
            listOf(
                "    repo: octocat/widgets\n    api_url: https://ghe.example.com/api/v3\n" to "makes Apps on github.com only",
                "    repo: octocat/widgets\n    app_client_id: Iv23liOld\n" to "already names the GitHub App Iv23liOld",
                "    repo: nobody/widgets\n" to "cannot tell whether nobody is an organization",
            )
        refusals.forEach { (provider, sentence) ->
            workflow(provider)
            val result = create()
            assertEquals(1, result.statusCode, result.stdout)
            assertContains(result.stderr, sentence)
        }
        workflow("    repo: octocat/widgets\n")
        assertContains(create("--org", "acme").stderr, "--org is acme, but the repository of the workflow belongs to octocat")
        assertContains(create("--name", "n".repeat(35)).stderr, "over GitHub's limit of 34")
        assertEquals(emptyList(), github.opened)
    }

    @Test
    fun `op-07 a GitHub tracker under trackers is read like tracker provider`() {
        fun trackers(provider: String) =
            project.resolve("WORKFLOW.md").writeText(
                "---\ntrackers:\n  - name: files\n    kind: files\n  - name: gh\n    kind: github\n    provider:\n$provider---\nPrompt\n",
            )

        trackers("      repo: octocat/widgets\n      api_url: https://ghe.example.com/api/v3\n")
        assertContains(create().stderr, "sets trackers[1].provider.api_url to https://ghe.example.com/api/v3, and this command makes Apps")
        trackers("      repo: octocat/widgets\n      app_client_id: Iv23liOld\n")
        assertContains(create().stderr, "already names the GitHub App Iv23liOld at trackers[1].provider.app_client_id")
        trackers("      repo: acme/widgets\n      token: \$GITHUB_TOKEN\n")
        github.appOwner = "acme"

        val result = create()

        assertEquals(0, result.statusCode, result.stderr)
        assertContains(github.formPage, "action=\"https://github.com/organizations/acme/settings/apps/new?state=")
        assertContains(result.stdout, "Then write these lines in WORKFLOW.md, under trackers[1].provider:")
        assertContains(result.stdout, "still sets trackers[1].provider.token. Remove it")
    }

    @Test
    fun `op-07 a malformed api_url and trackers of two owners are refused with a sentence`() {
        workflow("    repo: octocat/widgets\n    api_url: \"https://exa mple.com\"\n")
        assertContains(create().stderr, "makes Apps on github.com only")
        project.resolve("WORKFLOW.md").writeText(
            "---\ntracker:\n  kind: github\n  provider:\n    repo: octocat/widgets\n" +
                "trackers:\n  - name: gh\n    kind: github\n    provider:\n      repo: acme/tools\n---\nPrompt\n",
        )
        assertContains(create().stderr, "has GitHub trackers of octocat and acme")
        assertEquals(emptyList(), github.opened)
    }

    @Test
    fun `op-07 a key folder Loop cannot write is refused before the browser opens`() {
        workflow("    repo: octocat/widgets\n")
        loopHome.createDirectories()
        loopHome.resolve("github-apps").writeText("not a folder")

        val result = create()

        assertEquals(1, result.statusCode)
        assertContains(result.stderr, "cannot write the App's key to $loopHome/github-apps")
        assertEquals(emptyList(), github.opened)
    }

    @Test
    fun `op-14 on macOS too a key folder Loop cannot write is refused before the browser opens`() {
        workflow("    repo: octocat/widgets\n")
        loopHome.createDirectories()
        loopHome.resolve("github-apps").writeText("not a folder")

        val result = create(osName = "Mac OS X")

        assertEquals(1, result.statusCode)
        assertContains(result.stderr, "cannot write the App's key to $loopHome/github-apps")
        assertEquals(emptyList(), github.opened)
    }

    @Test
    fun `op-14 the printed export line reads the key file back in a shell, with a space in LOOP_HOME`() {
        loopHomeName = "loop home"
        workflow("    repo: octocat/widgets\n")

        val result = create()

        assertEquals(0, result.statusCode, result.stderr)
        val line =
            result.stdout
                .lines()
                .single { it.trimStart().startsWith("export LOOP_GITHUB_APP_KEY=") }
                .trim()
        val shell = ProcessBuilder("sh", "-c", "$line && printf %s \"\$LOOP_GITHUB_APP_KEY\"").redirectErrorStream(true).start()
        val read = shell.inputStream.bufferedReader().readText()
        assertEquals(0, shell.waitFor(), read)
        assertEquals(loopHome.resolve("github-apps/loop-octocat.pem").readText().trimEnd(), read)
    }

    @Test
    fun `op-07 a key that cannot be saved after GitHub gave it says how to get a new one`() {
        workflow("    repo: octocat/widgets\n")

        val result =
            create(
                browse = { link ->
                    // The folder passed its check; it becomes a file before GitHub comes back.
                    Files.delete(loopHome.resolve("github-apps"))
                    loopHome.resolve("github-apps").writeText("not a folder")
                    github.browser(link)
                },
            )

        assertEquals(1, result.statusCode)
        assertContains(
            result.stderr,
            "GitHub made the App loop-octocat at https://github.com/apps/loop-octocat, but Loop could not save its key",
        )
        assertContains(result.stderr, "Generate a new private key on that page, or delete the App there")
        assertEquals(200, github.callbackStatus)
    }

    @Test
    fun `op-07 with no answer from GitHub the command stops and says where to delete the App`() {
        workflow("    repo: octocat/widgets\n")

        val result = create("--no-browser", browse = { error("no browser") }, timeout = 300.milliseconds)

        assertEquals(1, result.statusCode)
        assertContains(result.stdout, "Open http://127.0.0.1:")
        assertContains(
            result.stderr,
            "GitHub did not come back within 0 minutes. If you made the App, delete it at https://github.com/settings/apps",
        )
    }
}
