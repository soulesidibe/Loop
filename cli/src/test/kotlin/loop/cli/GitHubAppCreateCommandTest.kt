package loop.cli

import com.github.ajalt.clikt.testing.CliktCommandTestResult
import com.github.ajalt.clikt.testing.test
import loop.core.secrets.KeychainSecrets
import loop.tracker.github.GitHubAppManifest
import loop.tracker.github.GitHubResponse
import loop.tracker.github.GitHubTransport
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyPairGenerator
import java.util.Base64
import kotlin.concurrent.thread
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

    private val pem by lazy {
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        "-----BEGIN PRIVATE KEY-----\n" + Base64.getMimeEncoder().encodeToString(pair.private.encoded) + "\n-----END PRIVATE KEY-----\n"
    }

    /** What the fake GitHub was asked, `METHOD url`. */
    private val asked = mutableListOf<String>()

    /** Who owns the App the fake GitHub makes, and its permissions. */
    private var appOwner = "octocat"
    private var permissions = GitHubAppManifest.PERMISSIONS

    /** The kind of each account, as `GET /users/{owner}` gives it. */
    private val kinds = mutableMapOf("octocat" to "User", "acme" to "Organization")

    private val github =
        GitHubTransport { method, url, _, _ ->
            asked += "$method $url"
            when {
                method == "GET" && url.path.startsWith("/users/") -> {
                    val type = kinds[url.path.removePrefix("/users/")]
                    if (type == null) GitHubResponse(404, emptyMap(), "{}") else GitHubResponse(200, emptyMap(), """{"type":"$type"}""")
                }
                method == "POST" && url.path == "/app-manifests/a1b2c3/conversions" ->
                    GitHubResponse(201, emptyMap(), app())
                else -> GitHubResponse(404, emptyMap(), "{}")
            }
        }

    private fun app(): String {
        val escaped = pem.replace("\n", "\\n")
        val granted = permissions.entries.joinToString(",") { "\"${it.key}\":\"${it.value}\"" }
        return """{"id":7,"slug":"loop-$appOwner","name":"loop-$appOwner","client_id":"Iv23liExample","client_secret":"cs-not-kept",""" +
            """"webhook_secret":"ws-not-kept","pem":"$escaped","html_url":"https://github.com/apps/loop-$appOwner",""" +
            """"owner":{"login":"$appOwner"},"permissions":{$granted}}"""
    }

    /** The links the browser was given, and what it saw: the form, then the callback's status and location. */
    private val opened = mutableListOf<String>()
    private var formPage = ""
    private var callbackStatus = 0
    private var callbackLocation: String? = null
    private var browserThread: Thread? = null

    /** A browser that opens the form, reads its state, and comes back to the callback as GitHub would. */
    private val browser: (String) -> Boolean = { link ->
        opened += link
        browserThread =
            thread {
                val http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
                formPage = http.send(HttpRequest.newBuilder(URI(link)).build(), HttpResponse.BodyHandlers.ofString()).body()
                val state = Regex("""state=([A-Za-z0-9_-]+)""").find(formPage)!!.groupValues[1]
                val origin = link.substringBeforeLast('/')
                val back =
                    http.send(
                        HttpRequest.newBuilder(URI("$origin/callback?code=a1b2c3&state=$state")).build(),
                        HttpResponse.BodyHandlers.ofString(),
                    )
                callbackStatus = back.statusCode()
                callbackLocation = back.headers().firstValue("Location").orElse(null)
            }
        true
    }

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
        browse: (String) -> Boolean = browser,
        timeout: Duration = 20.seconds,
    ): CliktCommandTestResult =
        GitHubAppCreateCommand(host(osName), github, browse, timeout).test(args.toList()).also { browserThread?.join(10_000) }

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
        assertEquals(302, callbackStatus)
        assertEquals("https://github.com/apps/loop-octocat/installations/new", callbackLocation)
        assertContains(formPage, "action=\"https://github.com/settings/apps/new?state=")
        assertContains(formPage, "&quot;name&quot;:&quot;loop-octocat&quot;")
        assertFalse(listOf("cs-not-kept", "ws-not-kept", "a1b2c3").any { it in result.stdout + result.stderr }, result.stdout)
        assertEquals(
            listOf("GET https://api.github.com/users/octocat", "POST https://api.github.com/app-manifests/a1b2c3/conversions"),
            asked,
        )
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
                .parse(pem),
            loop.tracker.github.GitHubAppKey
                .parse(stored),
        )
        assertEquals(emptyList(), Files.list(loopHome.resolve("github-apps")).use { it.toList() }, "the folder was checked, no key kept")
    }

    @Test
    fun `op-07 an organization's repository gets the App made in the organization`() {
        workflow("    repo: acme/widgets\n")
        appOwner = "acme"

        val result = create()

        assertEquals(0, result.statusCode, result.stderr)
        assertContains(result.stdout, "acme is an organization, so the App is made in it.")
        assertContains(formPage, "action=\"https://github.com/organizations/acme/settings/apps/new?state=")
        assertContains(result.stdout, "  approvers: [your-login]")
    }

    @Test
    fun `op-07 an App of another owner or with other permissions is refused, and its key is not kept`() {
        workflow("    repo: octocat/widgets\n")
        appOwner = "mallory"
        permissions = mapOf("contents" to "write", "administration" to "write")

        val result = create()

        assertEquals(1, result.statusCode)
        assertContains(result.stderr, "is not the one Loop asked for: it belongs to mallory, not to octocat")
        assertContains(result.stderr, "its permissions are contents write, administration write")
        assertEquals(200, callbackStatus)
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
        assertEquals(emptyList(), opened)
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
        appOwner = "acme"

        val result = create()

        assertEquals(0, result.statusCode, result.stderr)
        assertContains(formPage, "action=\"https://github.com/organizations/acme/settings/apps/new?state=")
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
        assertEquals(emptyList(), opened)
    }

    @Test
    fun `op-07 a key folder Loop cannot write is refused before the browser opens`() {
        workflow("    repo: octocat/widgets\n")
        loopHome.createDirectories()
        loopHome.resolve("github-apps").writeText("not a folder")

        val result = create()

        assertEquals(1, result.statusCode)
        assertContains(result.stderr, "cannot write the App's key to $loopHome/github-apps")
        assertEquals(emptyList(), opened)
    }

    @Test
    fun `op-14 on macOS too a key folder Loop cannot write is refused before the browser opens`() {
        workflow("    repo: octocat/widgets\n")
        loopHome.createDirectories()
        loopHome.resolve("github-apps").writeText("not a folder")

        val result = create(osName = "Mac OS X")

        assertEquals(1, result.statusCode)
        assertContains(result.stderr, "cannot write the App's key to $loopHome/github-apps")
        assertEquals(emptyList(), opened)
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
                    browser(link)
                },
            )

        assertEquals(1, result.statusCode)
        assertContains(
            result.stderr,
            "GitHub made the App loop-octocat at https://github.com/apps/loop-octocat, but Loop could not save its key",
        )
        assertContains(result.stderr, "Generate a new private key on that page, or delete the App there")
        assertEquals(200, callbackStatus)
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
