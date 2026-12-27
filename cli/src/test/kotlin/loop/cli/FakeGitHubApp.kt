package loop.cli

import loop.tracker.github.GitHubAppManifest
import loop.tracker.github.GitHubResponse
import loop.tracker.github.GitHubTransport
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import kotlin.concurrent.thread

/**
 * A fake GitHub that makes one App, `loop-<appOwner>`, and a browser that follows Loop's page over a real socket, for the
 * tests of `loop github-app create` and `loop init`. `GET /app` and the installation answer only a token that the App's own
 * key signed, as GitHub does.
 */
internal class FakeGitHubApp {
    private val pair: KeyPair by lazy(::newPair)
    val pem: String by lazy { pemOf(pair) }

    /** What GitHub was asked, `METHOD url`. */
    val asked = mutableListOf<String>()

    /** Who owns the App, and its permissions. */
    var appOwner = "octocat"
    var permissions: Map<String, String> = GitHubAppManifest.PERMISSIONS

    /** The kind of each account, as `GET /users/{owner}` gives it. */
    val kinds = mutableMapOf("octocat" to "User", "acme" to "Organization")

    /** How many times GitHub says that the App is not installed before it is, and what it answers in place of that. */
    var notInstalledFor = 0
    var installationStatus: Int? = null

    /** How many conversions of the code fail before one works. */
    var conversionsToFail = 0

    /** Whether nothing reaches GitHub. */
    var offline = false

    val transport =
        GitHubTransport { method, url, headers, _ ->
            asked += "$method $url"
            if (offline) throw IOException("no network")
            when {
                method == "GET" && url.path.startsWith("/users/") -> {
                    val type = kinds[url.path.removePrefix("/users/")]
                    if (type == null) answer(404) else answer(200, """{"type":"$type"}""")
                }
                method == "POST" && url.path == "/app-manifests/a1b2c3/conversions" ->
                    if (conversionsToFail-- > 0) answer(404) else answer(201, made())
                method == "GET" && url.path == "/app" -> if (signed(headers)) answer(200, described()) else answer(401)
                method == "GET" && url.path.endsWith("/installation") ->
                    when {
                        !signed(headers) -> answer(401)
                        installationStatus != null -> answer(installationStatus!!)
                        notInstalledFor-- > 0 -> answer(404)
                        else -> answer(200, """{"id":11}""")
                    }
                else -> answer(404)
            }
        }

    private fun answer(
        status: Int,
        body: String = "{}",
    ) = GitHubResponse(status, emptyMap(), body)

    private fun granted(): String = permissions.entries.joinToString(",") { "\"${it.key}\":\"${it.value}\"" }

    private fun made(): String {
        val escaped = pem.replace("\n", "\\n")
        return """{"id":7,"slug":"loop-$appOwner","name":"loop-$appOwner","client_id":"$CLIENT_ID","client_secret":"cs-not-kept",""" +
            """"webhook_secret":"ws-not-kept","pem":"$escaped","html_url":"https://github.com/apps/loop-$appOwner",""" +
            """"owner":{"login":"$appOwner"},"permissions":{${granted()}}}"""
    }

    private fun described(): String =
        """{"id":7,"slug":"loop-$appOwner","client_id":"$CLIENT_ID","owner":{"login":"$appOwner","type":"${kinds[appOwner]}"},""" +
            """"permissions":{${granted()}}}"""

    /** Whether the token is of this App and its key signed it. */
    private fun signed(headers: Map<String, String>): Boolean {
        val parts = headers["Authorization"].orEmpty().removePrefix("Bearer ").split('.')
        if (parts.size != 3) return false
        val decoder = Base64.getUrlDecoder()
        if ("\"iss\":\"$CLIENT_ID\"" !in String(decoder.decode(parts[1]))) return false
        return Signature.getInstance("SHA256withRSA").run {
            initVerify(pair.public)
            update("${parts[0]}.${parts[1]}".toByteArray())
            verify(decoder.decode(parts[2]))
        }
    }

    /** The links the browser was given, and what it saw: the form, then the callback's status and location. */
    val opened = mutableListOf<String>()
    var formPage = ""
        private set
    var callbackStatus = 0
        private set
    var callbackLocation: String? = null
        private set
    private var browserThread: Thread? = null

    /** A browser that opens the form, reads its state, and comes back to the callback as GitHub would. */
    val browser: (String) -> Boolean = { link ->
        opened += link
        if (link.startsWith("http://127.0.0.1")) {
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
        }
        true
    }

    fun awaitBrowser() {
        browserThread?.join(10_000)
    }

    companion object {
        const val CLIENT_ID = "Iv23liExample"

        private fun newPair(): KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

        private fun pemOf(pair: KeyPair): String =
            "-----BEGIN PRIVATE KEY-----\n" + Base64.getMimeEncoder().encodeToString(pair.private.encoded) + "\n-----END PRIVATE KEY-----\n"

        /** The key of another App. */
        fun otherPem(): String = pemOf(newPair())
    }
}
