package loop.tracker.github

import kotlinx.coroutines.test.runTest
import loop.api.TrackerError
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class GitHubAppAuthTest {
    private val github = FakeGitHub()
    private val clock = TestClock(Instant.parse("2026-12-16T10:00:00Z"))
    private val seen = mutableListOf<String>()
    private val installationUrl = "${FakeGitHub.API}/repos/${FakeGitHub.REPO}/installation"
    private val mintUrl = "${FakeGitHub.API}/app/installations/42/access_tokens"

    private val retired = mutableListOf<String>()

    private fun auth(hold: RateLimitHold = RateLimitHold(clock)) =
        GitHubAppAuth(
            clientId = "Iv23liExample",
            key = GitHubAppKey.parse(TestAppKeys.pkcs1Pem)!!,
            apiUrl = URI(FakeGitHub.API),
            owner = FakeGitHub.REPO.substringBefore('/'),
            repo = FakeGitHub.REPO.substringAfter('/'),
            transport = github,
            clock = clock,
            onToken = { seen += it },
            hold = hold,
            onRetired = { retired += it },
        )

    private fun minted(
        token: String,
        expiresAt: String,
    ) = FakeGitHub.response(201, """{"token":"$token","expires_at":"$expiresAt"}""")

    @Test
    fun `op-07 the first token looks up the installation, then gets a token with the App's own signed token`() =
        runTest {
            github.on(installationUrl, FakeGitHub.response(200, """{"id":42}"""))
            github.on("POST", mintUrl, minted("ghs_first", "2026-12-16T11:00:00Z"))

            assertEquals("ghs_first", auth().token())

            assertEquals(listOf("GET $installationUrl", "POST $mintUrl"), github.requests.map { "${it.method} ${it.url}" })
            val authorization = github.requests.map { it.headers.getValue("Authorization") }
            assertTrue(authorization.all { it.startsWith("Bearer ey") && it.count { c -> c == '.' } == 2 })
            assertEquals(listOf("ghs_first"), seen)
        }

    @Test
    fun `op-07 the token is kept until 5 minutes before it ends, then a new one is got from the kept installation`() =
        runTest {
            github.on(installationUrl, FakeGitHub.response(200, """{"id":42}"""))
            github.on("POST", mintUrl, minted("ghs_first", "2026-12-16T11:00:00Z"), minted("ghs_second", "2026-12-16T12:00:00Z"))
            val auth = auth()

            assertEquals("ghs_first", auth.token())
            clock.advance(54.minutes)
            assertEquals("ghs_first", auth.token())
            clock.advance(1.minutes)
            assertEquals("ghs_second", auth.token())

            assertEquals(1, github.requests.count { it.url == installationUrl })
            assertEquals(2, github.requests.count { it.url == mintUrl })
            assertEquals(listOf("ghs_first", "ghs_second"), seen)
        }

    @Test
    fun `op-07 an App not installed on the repository fails naming the App and the repository`() =
        runTest {
            github.on(installationUrl, FakeGitHub.response(404, """{"message":"Not Found"}"""))

            val error = assertFailsWith<TrackerError.Status> { auth().token() }

            assertEquals(404, error.status)
            assertEquals(
                "The tracker answered 404: the GitHub App Iv23liExample is not installed on ${FakeGitHub.REPO}, install it on that repository",
                error.message,
            )
        }

    @Test
    fun `Loop-641 the installation is asked at each call, only a 404 means not installed, and no token is made`() =
        runTest {
            github.on(
                installationUrl,
                FakeGitHub.response(404, """{"message":"Not Found"}"""),
                FakeGitHub.response(401, """{"message":"Bad credentials"}"""),
                FakeGitHub.response(200, """{"id":42}"""),
            )
            val auth = auth()

            assertFalse(auth.installed())
            assertEquals(401, assertFailsWith<TrackerError.Status> { auth.installed() }.status)
            assertTrue(auth.installed())

            assertEquals(List(3) { "GET $installationUrl" }, github.requests.map { "${it.method} ${it.url}" })
            assertEquals(emptyList(), seen)
        }

    @Test
    fun `Loop-641 the App is described with its owner and permissions, and an answer with no valid slug or owner is malformed`() =
        runTest {
            val url = "${FakeGitHub.API}/app"
            github.on(
                url,
                FakeGitHub.response(
                    200,
                    """{"slug":"loop-acme","client_id":"Iv23liExample","owner":{"login":"acme","type":"Organization"},""" +
                        """"permissions":{"issues":"write","metadata":"read"}}""",
                ),
                FakeGitHub.response(200, """{"slug":"loop-octocat","owner":{"login":"octocat","type":"User"}}"""),
                FakeGitHub.response(200, """{"slug":"../loop","owner":{"login":"octocat","type":"User"}}"""),
                FakeGitHub.response(200, """{"slug":"loop-octocat"}"""),
                FakeGitHub.response(401, """{"message":"Bad credentials"}"""),
            )
            val auth = auth()

            val organization = auth.describe()
            assertEquals(listOf("loop-acme", "Iv23liExample", "acme"), organization.run { listOf(slug, clientId, owner) })
            assertTrue(organization.inOrganization)
            assertEquals(mapOf("issues" to "write", "metadata" to "read"), organization.permissions)
            val person = auth.describe()
            assertFalse(person.inOrganization)
            assertEquals("Iv23liExample", person.clientId)
            assertEquals(emptyMap(), person.permissions)
            assertFailsWith<TrackerError.Malformed> { auth.describe() }
            assertFailsWith<TrackerError.Malformed> { auth.describe() }
            assertEquals(401, assertFailsWith<TrackerError.Status> { auth.describe() }.status)
        }

    @Test
    fun `op-07 a token refused with 404 looks the installation up again next time`() =
        runTest {
            github.on(installationUrl, FakeGitHub.response(200, """{"id":42}"""))
            github.on("POST", mintUrl, FakeGitHub.response(404, """{"message":"Not Found"}"""), minted("ghs_after", "2026-12-16T11:00:00Z"))
            val auth = auth()

            assertFailsWith<TrackerError.Status> { auth.token() }
            assertEquals("ghs_after", auth.token())

            assertEquals(2, github.requests.count { it.url == installationUrl })
        }

    @Test
    fun `op-07 an unreachable GitHub is unavailable, and a token with no end date is malformed`() =
        runTest {
            github.unreachable = true
            assertFailsWith<TrackerError.Unavailable> { auth().token() }

            github.unreachable = false
            github.on(installationUrl, FakeGitHub.response(200, """{"id":42}"""))
            github.on("POST", mintUrl, FakeGitHub.response(201, """{"token":"ghs_x"}"""))
            assertFailsWith<TrackerError.Malformed> { auth().token() }
            assertTrue(seen.isEmpty())
        }

    @Test
    fun `op-07 a rate limit answer is a rate limit, with the time GitHub gives, and a 5xx keeps its status`() =
        runTest {
            github.on(installationUrl, FakeGitHub.response(200, """{"id":42}"""))
            github.on(
                "POST",
                mintUrl,
                FakeGitHub.response(429, """{"message":"slow down"}""", "Retry-After" to "60"),
                FakeGitHub.response(
                    403,
                    """{"message":"API rate limit exceeded"}""",
                    "X-RateLimit-Remaining" to "0",
                    "X-RateLimit-Reset" to "1797415200",
                ),
                FakeGitHub.response(503, """{"message":"Unavailable"}"""),
                FakeGitHub.response(403, """{"message":"Resource not accessible by integration"}"""),
            )
            val auth = auth()

            assertEquals(clock.now() + 60.seconds, assertFailsWith<TrackerError.RateLimited> { auth.token() }.retryAt)
            clock.advance(60.seconds)
            assertEquals(Instant.fromEpochSeconds(1797415200), assertFailsWith<TrackerError.RateLimited> { auth.token() }.retryAt)
            clock.advance(60.seconds)
            assertEquals(503, assertFailsWith<TrackerError.Status> { auth.token() }.status)
            assertEquals(403, assertFailsWith<TrackerError.Status> { auth.token() }.status)
            assertTrue(seen.isEmpty())
        }

    @Test
    fun `op-07 a token GitHub refused is dropped and the next call gets a new one, another token is no reason`() =
        runTest {
            github.on(installationUrl, FakeGitHub.response(200, """{"id":42}"""))
            github.on("POST", mintUrl, minted("ghs_old", "2026-12-16T11:00:00Z"), minted("ghs_new", "2026-12-16T11:00:00Z"))
            val auth = auth()
            assertEquals("ghs_old", auth.token())

            auth.refused("ghs_other")
            assertEquals("ghs_old", auth.token())
            auth.refused("ghs_old")
            assertEquals("ghs_new", auth.token())

            assertEquals(listOf("ghs_old", "ghs_new"), seen)
        }

    @Test
    fun `op-07 the bot login is the App's slug with bot, read once`() =
        runTest {
            github.on("${FakeGitHub.API}/app", FakeGitHub.response(200, """{"id":7,"slug":"example-loop"}"""))
            val auth = auth()

            assertEquals("example-loop[bot]", auth.botLogin())
            assertEquals("example-loop[bot]", auth.botLogin())

            assertEquals(1, github.requests.size)
        }

    @Test
    fun `op-14 a token is asked for the configured repository only, as JSON`() =
        runTest {
            github.on(installationUrl, FakeGitHub.response(200, """{"id":42}"""))
            github.on("POST", mintUrl, minted("ghs_first", "2026-12-16T11:00:00Z"))

            auth().token()

            val mint = github.requests.single { it.url == mintUrl }
            assertEquals("""{"repositories":["${FakeGitHub.REPO.substringAfter('/')}"]}""", mint.body)
            assertEquals("application/json", mint.headers["Content-Type"])
        }

    @Test
    fun `op-14 a rate limit answer holds the next App request, and the hold it shares, until its time`() =
        runTest {
            val hold = RateLimitHold(clock)
            github.on(installationUrl, FakeGitHub.response(200, """{"id":42}"""))
            github.on(
                "POST",
                mintUrl,
                FakeGitHub.response(429, """{"message":"slow down"}""", "Retry-After" to "60"),
                minted("ghs_after", "2026-12-16T12:00:00Z"),
            )
            val auth = auth(hold)

            assertFailsWith<TrackerError.RateLimited> { auth.token() }
            val sent = github.requests.size
            val until = clock.now() + 60.seconds
            assertEquals(until, assertFailsWith<TrackerError.RateLimited> { auth.token() }.retryAt)
            assertEquals(until, assertFailsWith<TrackerError.RateLimited> { auth.botLogin() }.retryAt)
            assertEquals(until, assertFailsWith<TrackerError.RateLimited> { hold.ticket() }.retryAt)
            assertEquals(sent, github.requests.size, "nothing is sent while the hold lasts")

            clock.advance(60.seconds)
            assertEquals("ghs_after", auth.token())
        }

    @Test
    fun `op-14 a limited 403 on the installation lookup holds too, a secondary limit with no time for a minute`() =
        runTest {
            val hold = RateLimitHold(clock)
            github.on(
                installationUrl,
                FakeGitHub.response(
                    403,
                    """{"message":"API rate limit exceeded"}""",
                    "X-RateLimit-Remaining" to "0",
                    "X-RateLimit-Reset" to "1797418800",
                ),
            )
            github.on("${FakeGitHub.API}/app", FakeGitHub.response(429, """{"message":"secondary rate limit"}"""))
            val auth = auth(hold)

            assertFailsWith<TrackerError.RateLimited> { auth.token() }
            assertEquals(Instant.fromEpochSeconds(1797418800), assertFailsWith<TrackerError.RateLimited> { hold.ticket() }.retryAt)
            assertEquals(1, github.requests.size)

            val other = RateLimitHold(clock)
            assertFailsWith<TrackerError.RateLimited> { auth(other).botLogin() }
            assertEquals(clock.now() + 60.seconds, assertFailsWith<TrackerError.RateLimited> { other.ticket() }.retryAt)
        }

    @Test
    fun `op-14 the identity holds a SHA-256 digest of the key, never its hash code`() {
        val digest =
            java.security.MessageDigest
                .getInstance("SHA-256")
                .digest(TestAppKeys.pair.private.encoded)
                .joinToString("") { "%02x".format(it) }

        assertEquals("${FakeGitHub.API}|Iv23liExample|$digest|${FakeGitHub.REPO}", auth().identity)
    }

    @Test
    fun `op-14 a token is retired once it ended, never by count, so close refusals forget no live token`() =
        runTest {
            github.on(installationUrl, FakeGitHub.response(200, """{"id":42}"""))
            github.on(
                "POST",
                mintUrl,
                minted("ghs_one", "2026-12-16T11:00:00Z"),
                minted("ghs_two", "2026-12-16T11:00:00Z"),
                minted("ghs_three", "2026-12-16T11:00:00Z"),
                minted("ghs_four", "2026-12-16T12:00:00Z"),
            )
            val auth = auth()

            auth.refused(auth.token())
            auth.refused(auth.token())
            assertEquals("ghs_three", auth.token())
            assertEquals(emptyList(), retired, "the refused tokens have not ended, an echo of one is still hidden")
            clock.advance(56.minutes)
            assertEquals("ghs_four", auth.token())
            assertEquals(emptyList(), retired)
            clock.advance(4.minutes)
            assertEquals("ghs_four", auth.token())
            assertEquals(listOf("ghs_one", "ghs_two", "ghs_three"), retired)
            auth.token()
            assertEquals(listOf("ghs_one", "ghs_two", "ghs_three"), retired, "each token is retired once")
        }

    @Test
    fun `op-14 a 404 on the kept installation looks it up again and gets the token in the same call`() =
        runTest {
            val reinstalledUrl = "${FakeGitHub.API}/app/installations/77/access_tokens"
            github.on(installationUrl, FakeGitHub.response(200, """{"id":42}"""), FakeGitHub.response(200, """{"id":77}"""))
            github.on("POST", mintUrl, minted("ghs_old", "2026-12-16T11:00:00Z"), FakeGitHub.response(404, """{"message":"Not Found"}"""))
            github.on("POST", reinstalledUrl, minted("ghs_reinstalled", "2026-12-16T11:00:00Z"))
            val auth = auth()
            assertEquals("ghs_old", auth.token())

            auth.refused("ghs_old")
            assertEquals("ghs_reinstalled", auth.token())

            assertEquals(
                listOf("GET $installationUrl", "POST $mintUrl", "POST $mintUrl", "GET $installationUrl", "POST $reinstalledUrl"),
                github.requests.map { "${it.method} ${it.url}" },
            )
            assertEquals("ghs_reinstalled", auth.token(), "the new installation is kept")
            assertEquals(5, github.requests.size)
        }

    @Test
    fun `op-14 a 404 again on the new installation fails, and the next call looks it up again`() =
        runTest {
            github.on(
                installationUrl,
                FakeGitHub.response(200, """{"id":42}"""),
                FakeGitHub.response(200, """{"id":42}"""),
                FakeGitHub.response(200, """{"id":42}"""),
            )
            github.on(
                "POST",
                mintUrl,
                minted("ghs_old", "2026-12-16T11:00:00Z"),
                FakeGitHub.response(404, """{"message":"Not Found"}"""),
                FakeGitHub.response(404, """{"message":"Not Found"}"""),
                minted("ghs_back", "2026-12-16T11:00:00Z"),
            )
            val auth = auth()
            auth.refused(auth.token())

            assertEquals(404, assertFailsWith<TrackerError.Status> { auth.token() }.status)
            assertEquals("ghs_back", auth.token())

            assertEquals(3, github.requests.count { it.url == installationUrl })
        }

    @Test
    fun `op-07 its text names the App and the repository, never a key or token`() {
        assertEquals("GitHubAppAuth(clientId=Iv23liExample, repo=${FakeGitHub.REPO})", auth().toString())
    }
}
