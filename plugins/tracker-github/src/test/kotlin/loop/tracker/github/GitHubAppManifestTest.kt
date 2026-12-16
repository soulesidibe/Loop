package loop.tracker.github

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import loop.api.TrackerError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * op-07: GitHub's App manifest flow as `loop github-app create` runs it: the manifest, the form and install URLs, the
 * owner's kind, the code traded for the App, and the checks on the App GitHub gives.
 */
class GitHubAppManifestTest {
    private val github = FakeGitHub()
    private val conversion = "${FakeGitHub.API}/app-manifests/a1b2c3/conversions"

    private fun created(
        owner: String = "octocat",
        permissions: Map<String, String> = GitHubAppManifest.PERMISSIONS,
        pem: String = TestAppKeys.pkcs1Pem,
    ): String =
        JsonObject(
            mapOf(
                "id" to JsonPrimitive(7),
                "slug" to JsonPrimitive("loop-octocat"),
                "name" to JsonPrimitive("loop-octocat"),
                "client_id" to JsonPrimitive("Iv23liExample"),
                "client_secret" to JsonPrimitive("secret-not-kept"),
                "webhook_secret" to JsonPrimitive("hook-not-kept"),
                "pem" to JsonPrimitive(pem),
                "html_url" to JsonPrimitive("https://github.com/apps/loop-octocat"),
                "owner" to JsonObject(mapOf("login" to JsonPrimitive(owner), "type" to JsonPrimitive("User"))),
                "permissions" to JsonObject(permissions.mapValues { JsonPrimitive(it.value) }),
            ),
        ).toString()

    @Test
    fun `op-07 the manifest asks for a private App with Loop's permissions, no webhook and no event`() {
        val manifest = Json.parseToJsonElement(GitHubAppManifest.manifest("loop-octocat", "http://127.0.0.1:4321/callback")).jsonObject

        assertEquals("\"loop-octocat\"", manifest["name"].toString())
        assertEquals("\"http://127.0.0.1:4321/callback\"", manifest["redirect_url"].toString())
        assertEquals("false", manifest["public"].toString())
        assertEquals("""{"url":"https://github.com/soulesidibe/Loop","active":false}""", manifest["hook_attributes"].toString())
        assertEquals(
            """{"issues":"write","pull_requests":"write","contents":"write","actions":"read","metadata":"read"}""",
            manifest["default_permissions"].toString(),
        )
        assertEquals("[]", manifest["default_events"].toString())
        assertNull(Json.parseToJsonElement(GitHubAppManifest.manifest(null, "http://x")).jsonObject["name"])
    }

    @Test
    fun `op-07 the form goes to the account's settings or the organization's, with the state`() {
        assertEquals("https://github.com/settings/apps/new?state=s-1", GitHubAppManifest.formUrl(null, "s-1"))
        assertEquals("https://github.com/organizations/acme/settings/apps/new?state=s-1", GitHubAppManifest.formUrl("acme", "s-1"))
        assertEquals("https://github.com/apps/loop-acme/installations/new", GitHubAppManifest.installUrl("loop-acme"))
        assertEquals("https://github.com/organizations/acme/settings/apps", GitHubAppManifest.settingsUrl("acme"))
    }

    @Test
    fun `op-07 a default name over 34 characters is left to GitHub's form, a given one is refused`() {
        assertEquals("loop-octocat", GitHubAppManifest.defaultName("octocat"))
        assertNull(GitHubAppManifest.defaultName("a".repeat(30)))
        assertEquals(
            "the name of the App has 35 characters, over GitHub's limit of 34",
            GitHubAppManifest.nameProblem("n".repeat(35)),
        )
        assertNull(GitHubAppManifest.nameProblem("n".repeat(34)))
    }

    @Test
    fun `op-07 the owner's kind is read with no token`() =
        runTest {
            github.on("${FakeGitHub.API}/users/acme", FakeGitHub.response(200, """{"login":"acme","type":"Organization"}"""))
            github.on("${FakeGitHub.API}/users/octocat", FakeGitHub.response(200, """{"login":"octocat","type":"User"}"""))

            assertEquals(GitHubAppManifest.OwnerKind.Organization, GitHubAppManifest.ownerKind("acme", github))
            assertEquals(GitHubAppManifest.OwnerKind.User, GitHubAppManifest.ownerKind("octocat", github))
            assertTrue(github.requests.none { "Authorization" in it.headers })
            assertIs<TrackerError.Status>(runCatching { GitHubAppManifest.ownerKind("nobody", github) }.exceptionOrNull())
        }

    @Test
    fun `op-07 the code is traded for the App, its key on one line, with no token`() =
        runTest {
            github.on("POST", conversion, FakeGitHub.response(201, created()))

            val app = GitHubAppManifest.convert("a1b2c3", github)

            assertEquals("loop-octocat", app.slug)
            assertEquals("Iv23liExample", app.clientId)
            assertEquals("octocat", app.owner)
            assertEquals(GitHubAppKey.parse(TestAppKeys.pkcs1Pem), app.key)
            assertFalse('\n' in app.pem || "-----" in app.pem, "the key is not on one line")
            assertEquals(GitHubAppKey.parse(TestAppKeys.pkcs1Pem), GitHubAppKey.parse(app.pem))
            assertTrue(
                github.requests
                    .single()
                    .headers.keys
                    .none { it == "Authorization" },
            )
            assertFalse("secret" in app.toString() || app.pem in app.toString())
        }

    @Test
    fun `op-07 a refused code names the status only, and a code Loop does not read is never sent`() =
        runTest {
            github.on("POST", conversion, FakeGitHub.response(404, """{"message":"Not Found a1b2c3"}"""))

            val refused = assertIs<TrackerError.Status>(runCatching { GitHubAppManifest.convert("a1b2c3", github) }.exceptionOrNull())
            assertFalse("a1b2c3" in refused.message.orEmpty(), refused.message)
            assertIs<TrackerError.Rejected>(runCatching { GitHubAppManifest.convert("../user", github) }.exceptionOrNull())
            assertEquals(1, github.requests.size)
        }

    @Test
    fun `op-07 an App of another owner or with other permissions is not the one Loop asked for`() =
        runTest {
            github.on(
                "POST",
                conversion,
                FakeGitHub.response(201, created()),
                FakeGitHub.response(
                    201,
                    created(owner = "mallory", permissions = mapOf("contents" to "write", "administration" to "write")),
                ),
            )
            val ours = GitHubAppManifest.convert("a1b2c3", github)
            val theirs = GitHubAppManifest.convert("a1b2c3", github)

            assertEquals(emptyList(), GitHubAppManifest.problems(ours, "OctoCat"))
            assertEquals(emptyList(), GitHubAppManifest.problems(ours, null))
            assertEquals(
                listOf(
                    "it belongs to mallory, not to octocat, so it cannot be installed on the repository of the workflow",
                    "its permissions are contents write, administration write, not the ones Loop asked for",
                ),
                GitHubAppManifest.problems(theirs, "octocat"),
            )
        }

    @Test
    fun `op-07 an extra read permission is kept, a lower, missing or extra write permission is refused`() =
        runTest {
            val asked = GitHubAppManifest.PERMISSIONS
            val cases =
                listOf(
                    asked + ("emails" to "read") to true,
                    asked + ("issues" to "admin") to true,
                    asked + ("issues" to "read") to false,
                    asked - "metadata" to false,
                    asked + ("administration" to "write") to false,
                    asked + ("secrets" to "something-new") to false,
                )
            cases.forEach { (permissions, kept) ->
                github.on("POST", conversion, FakeGitHub.response(201, created(permissions = permissions)))
                val app = GitHubAppManifest.convert("a1b2c3", github)
                assertEquals(kept, GitHubAppManifest.problems(app, "octocat").isEmpty(), permissions.toString())
            }
        }
}
