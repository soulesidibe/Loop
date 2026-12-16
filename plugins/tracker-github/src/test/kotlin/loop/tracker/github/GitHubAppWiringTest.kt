package loop.tracker.github

import kotlinx.coroutines.test.runTest
import loop.api.SecretRedactor
import loop.api.TrackerError
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** op-07: the tracker, its client and the run's clients send a GitHub App's current installation token. */
class GitHubAppWiringTest {
    private val github = FakeGitHub()
    private val clock = TestClock(Instant.parse("2026-12-16T10:00:00Z"))
    private val installationUrl = "${FakeGitHub.API}/repos/${FakeGitHub.REPO}/installation"
    private val mintUrl = "${FakeGitHub.API}/app/installations/42/access_tokens"
    private val app = GitHubAppSettings("Iv23liExample", GitHubAppKey.parse(TestAppKeys.pkcs1Pem)!!)

    private fun settings(app: GitHubAppSettings = this.app) =
        GitHubTrackerSettings(
            owner = FakeGitHub.REPO.substringBefore('/'),
            repo = FakeGitHub.REPO.substringAfter('/'),
            token = null,
            apiUrl = URI(FakeGitHub.API),
            app = app,
        )

    private fun minted(
        token: String,
        expiresAt: String,
    ) = FakeGitHub.response(201, """{"token":"$token","expires_at":"$expiresAt"}""")

    @Test
    fun `op-07 a client reads its credential's token on every request`() =
        runTest {
            val tokens = ArrayDeque(listOf("ghs_one", "ghs_two"))
            val client = GitHubClient(URI(FakeGitHub.API), GitHubCredential { tokens.removeFirst() }, github, clock)
            github.on("${FakeGitHub.API}/x", FakeGitHub.response(200, "{}"))
            github.on("POST", "${FakeGitHub.API}/x", FakeGitHub.response(200, "{}"))

            client.send("GET", URI("${FakeGitHub.API}/x"), emptySet())
            client.send("POST", URI("${FakeGitHub.API}/x"), emptySet(), body = "{}")

            assertEquals(listOf("Bearer ghs_one", "Bearer ghs_two"), github.requests.map { it.headers.getValue("Authorization") })
            assertEquals("application/json", github.requests.last().headers["Content-Type"])
        }

    @Test
    fun `op-07 a 401 tells the credential the token it sent was refused`() =
        runTest {
            val refused = mutableListOf<String>()
            val credential =
                object : GitHubCredential {
                    override suspend fun token(): String = "ghs_sent"

                    override suspend fun refused(token: String) {
                        refused += token
                    }
                }
            val client = GitHubClient(URI(FakeGitHub.API), credential, github, clock)
            github.on("${FakeGitHub.API}/x", FakeGitHub.response(401, """{"message":"Bad credentials"}"""), FakeGitHub.response(403, "{}"))

            runCatching { client.send("GET", URI("${FakeGitHub.API}/x"), emptySet()) }
            runCatching { client.send("GET", URI("${FakeGitHub.API}/x"), emptySet()) }

            assertEquals(listOf("ghs_sent"), refused, "a 403 is a missing permission, not a revoked token")
        }

    /** A credential that can get a new token, as a GitHub App does: [tokens] in turn, each refused one recorded. */
    private class Refreshable(
        vararg tokens: String,
    ) : GitHubCredential {
        private val left = ArrayDeque(tokens.toList())
        private var current: String? = null
        val refused = mutableListOf<String>()

        override val refreshable: Boolean get() = true

        override suspend fun token(): String = current ?: left.removeFirst().also { current = it }

        override suspend fun refused(token: String) {
            refused += token
            if (current == token) current = null
        }
    }

    @Test
    fun `op-14 a 401 to a refreshable credential is sent again once with a new token, and succeeds`() =
        runTest {
            val credential = Refreshable("ghs_revoked", "ghs_fresh")
            val client = GitHubClient(URI(FakeGitHub.API), credential, github, clock)
            github.on(
                "POST",
                "${FakeGitHub.API}/x",
                FakeGitHub.response(401, """{"message":"Bad credentials"}"""),
                FakeGitHub.response(201, "{}"),
            )

            val response = client.send("POST", URI("${FakeGitHub.API}/x"), emptySet(), body = """{"a":1}""")

            assertEquals(201, response?.status)
            assertEquals(listOf("Bearer ghs_revoked", "Bearer ghs_fresh"), github.requests.map { it.headers.getValue("Authorization") })
            assertEquals(listOf("""{"a":1}""", """{"a":1}"""), github.requests.map { it.body })
            assertEquals(listOf("ghs_revoked"), credential.refused)
        }

    @Test
    fun `op-14 a second 401 fails the call, one retry only, and a fixed token is never sent again`() =
        runTest {
            val credential = Refreshable("ghs_one", "ghs_two", "ghs_three")
            val client = GitHubClient(URI(FakeGitHub.API), credential, github, clock)
            github.on("${FakeGitHub.API}/x", FakeGitHub.response(401, """{"message":"Bad credentials"}"""))

            val error = assertFailsWith<TrackerError.Status> { client.send("GET", URI("${FakeGitHub.API}/x"), emptySet()) }

            assertEquals(401, error.status)
            assertEquals(2, github.requests.size)
            assertEquals(listOf("ghs_one", "ghs_two"), credential.refused)

            github.requests.clear()
            val fixed = GitHubClient(URI(FakeGitHub.API), "ghp_fixed0123456789", github, clock)
            assertFailsWith<TrackerError.Status> { fixed.send("GET", URI("${FakeGitHub.API}/x"), emptySet()) }
            assertEquals(1, github.requests.size)
        }

    @Test
    fun `op-14 a 401 after the App was installed again gets a token of the new installation, and the retry succeeds`() =
        runTest {
            val reinstalledUrl = "${FakeGitHub.API}/app/installations/77/access_tokens"
            github.on(installationUrl, FakeGitHub.response(200, """{"id":42}"""), FakeGitHub.response(200, """{"id":77}"""))
            github.on(
                "POST",
                mintUrl,
                minted("ghs_revoked", "2026-12-16T11:00:00Z"),
                FakeGitHub.response(404, """{"message":"Not Found"}"""),
            )
            github.on("POST", reinstalledUrl, minted("ghs_reinstalled", "2026-12-16T11:00:00Z"))
            github.on(
                "POST",
                "${FakeGitHub.API}/x",
                FakeGitHub.response(401, """{"message":"Bad credentials"}"""),
                FakeGitHub.response(201, "{}"),
            )
            val retries = mutableListOf<String>()
            val clients = GitHubClients(github, clock, onRetry = { retries += it })
            val client = clients.client(URI(FakeGitHub.API), clients.credential(settings()))

            val response = client.send("POST", URI("${FakeGitHub.API}/x"), emptySet(), body = """{"a":1}""")

            assertEquals(201, response?.status)
            assertEquals(
                listOf(
                    "GET $installationUrl",
                    "POST $mintUrl",
                    "POST ${FakeGitHub.API}/x",
                    "POST $mintUrl",
                    "GET $installationUrl",
                    "POST $reinstalledUrl",
                    "POST ${FakeGitHub.API}/x",
                ),
                github.requests.map { "${it.method} ${it.url}" },
            )
            assertEquals(
                "Bearer ghs_reinstalled",
                github.requests
                    .last()
                    .headers
                    .getValue("Authorization"),
            )
            assertEquals(
                listOf(
                    "GitHub refused the installation token of the GitHub App Iv23liExample, the request POST /x is sent again with a new token",
                ),
                retries,
            )
        }

    @Test
    fun `op-14 the App's requests and its client share one rate limit hold`() =
        runTest {
            github.on(installationUrl, FakeGitHub.response(200, """{"id":42}"""))
            github.on("POST", mintUrl, FakeGitHub.response(429, """{"message":"slow down"}""", "Retry-After" to "60"))
            val clients = GitHubClients(github, clock)
            val client = clients.client(URI(FakeGitHub.API), clients.credential(settings()))

            assertFailsWith<TrackerError.RateLimited> { client.send("GET", URI(FakeGitHub.listUrl("open")), emptySet()) }
            val sent = github.requests.size
            val error = assertFailsWith<TrackerError.RateLimited> { client.send("GET", URI(FakeGitHub.listUrl("open")), emptySet()) }

            assertEquals(clock.now() + 60.seconds, error.retryAt)
            assertEquals(sent, github.requests.size, "the held client sends nothing, the App asks for no token")
        }

    @Test
    fun `op-14 a redactor wired to the run's clients forgets each installation token once it ended`() =
        runTest {
            val redactor = SecretRedactor(patterns = emptyList())
            github.on(installationUrl, FakeGitHub.response(200, """{"id":42}"""))
            github.on(
                "POST",
                mintUrl,
                minted("ghs_one0123456789", "2026-12-16T11:00:00Z"),
                minted("ghs_two0123456789", "2026-12-16T11:56:00Z"),
                minted("ghs_three0123456789", "2026-12-16T12:52:00Z"),
            )
            val clients =
                GitHubClients(
                    github,
                    clock,
                    onToken = { redactor.learn(mapOf("GITHUB_APP_TOKEN" to it)) },
                    onRetired = { redactor.forget(mapOf("GITHUB_APP_TOKEN" to it)) },
                )
            val credential = clients.credential(settings())

            repeat(3) {
                credential.token()
                clock.advance(56.minutes)
            }

            assertEquals(
                "ghs_one0123456789 [redacted:GITHUB_APP_TOKEN] [redacted:GITHUB_APP_TOKEN]",
                redactor.redact("ghs_one0123456789 ghs_two0123456789 ghs_three0123456789"),
            )
        }

    @Test
    fun `op-07 the tracker of an App reads issues with the installation token, a new one after the hour`() =
        runTest {
            github.on(installationUrl, FakeGitHub.response(200, """{"id":42}"""))
            github.on(
                "POST",
                mintUrl,
                minted("ghs_first0123456789", "2026-12-16T11:00:00Z"),
                minted("ghs_second0123456789", "2026-12-16T12:00:00Z"),
            )
            github.on(FakeGitHub.listUrl("open"), FakeGitHub.json(emptyList()))
            github.on("${FakeGitHub.API}/app", FakeGitHub.response(200, """{"id":7,"slug":"example-loop"}"""))
            val tracker = GitHubTracker(settings(), github, clock, clients = GitHubClients(github, clock))

            tracker.fetchIssuesByStates(listOf("open")).getOrThrow()
            clock.advance(56.minutes)
            tracker.fetchIssuesByStates(listOf("open")).getOrThrow()

            val reads = github.requests.filter { it.url == FakeGitHub.listUrl("open") }.map { it.headers.getValue("Authorization") }
            assertEquals(listOf("Bearer ghs_first0123456789", "Bearer ghs_second0123456789"), reads)
        }

    @Test
    fun `op-07 one App on one repository is one credential for every caller, a changed key is another`() {
        val clients = GitHubClients(github, clock)

        val first = clients.credential(settings())
        assertSame(first, clients.credential(settings()))
        assertSame(clients.client(URI(FakeGitHub.API), first), clients.client(URI(FakeGitHub.API), clients.credential(settings())))

        val otherKey = GitHubAppSettings("Iv23liExample", GitHubAppKey.parse(TestAppKeys.otherPkcs1Pem)!!)
        assertNotSame(first, clients.credential(settings(otherKey)))
    }

    @Test
    fun `op-07 a token tracker keeps one client per token`() {
        val clients = GitHubClients(github, clock)
        val settings = GitHubTrackerSettings(owner = "o", repo = "r", token = "ghp_0123456789abcdefghijklmnopqrstuvwxyz")

        assertSame(clients.client(settings.apiUrl, clients.credential(settings)), clients.client(settings.apiUrl, settings.token!!))
    }

    @Test
    fun `op-07 the run's clients hand each new installation token to their listener before it is used`() =
        runTest {
            val seen = mutableListOf<String>()
            github.on(installationUrl, FakeGitHub.response(200, """{"id":42}"""))
            github.on("POST", mintUrl, minted("ghs_first0123456789", "2026-12-16T11:00:00Z"))
            val clients = GitHubClients(github, clock, onToken = { seen += it })

            clients.credential(settings()).token()

            assertEquals(listOf("ghs_first0123456789"), seen)
            assertTrue(github.requests.none { it.headers["Authorization"] == "Bearer ghs_first0123456789" })
        }
}
