package loop.tracker.github

import kotlinx.coroutines.test.runTest
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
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
