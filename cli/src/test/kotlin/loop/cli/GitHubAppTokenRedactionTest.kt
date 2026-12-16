package loop.cli

import kotlinx.coroutines.runBlocking
import loop.api.SecretRedactor
import loop.tracker.github.GitHubAppKey
import loop.tracker.github.GitHubAppSettings
import loop.tracker.github.GitHubResponse
import loop.tracker.github.GitHubTransport
import java.net.URI
import java.security.KeyPairGenerator
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/** op-14: the run's GitHub clients make its redactor learn each installation token, and forget each retired one. */
class GitHubAppTokenRedactionTest {
    private var now = Instant.parse("2026-12-16T10:00:00Z")
    private val clock =
        object : Clock {
            override fun now(): Instant = now
        }

    private var minted = 0

    private val github =
        GitHubTransport { method, url, _, _ ->
            when {
                method == "GET" && url.path == "/repos/acme/widgets/installation" -> GitHubResponse(200, emptyMap(), """{"id":42}""")
                method == "POST" && url.path == "/app/installations/42/access_tokens" -> {
                    minted++
                    GitHubResponse(201, emptyMap(), """{"token":"ghs_op14Token$minted","expires_at":"${now + 60.minutes}"}""")
                }
                else -> GitHubResponse(404, emptyMap(), "{}")
            }
        }

    private val key: GitHubAppKey by lazy {
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val pem =
            "-----BEGIN PRIVATE KEY-----\n" + Base64.getMimeEncoder().encodeToString(pair.private.encoded) + "\n-----END PRIVATE KEY-----\n"
        checkNotNull(GitHubAppKey.parse(pem))
    }

    @Test
    fun `op-14 a token the App retired is forgotten, the current and the previous ones stay redacted`() =
        runBlocking {
            val redactor = SecretRedactor(patterns = emptyList())
            val app =
                gitHubClients(
                    redactor,
                    github,
                    clock,
                ).app(URI("https://api.github.com"), GitHubAppSettings("Iv23liExample", key), "acme", "widgets")

            repeat(3) {
                app.token()
                now += 60.minutes
            }

            assertEquals(
                "ghs_op14Token1 [redacted:GITHUB_APP_TOKEN] [redacted:GITHUB_APP_TOKEN]",
                redactor.redact("ghs_op14Token1 ghs_op14Token2 ghs_op14Token3"),
            )
        }
}
