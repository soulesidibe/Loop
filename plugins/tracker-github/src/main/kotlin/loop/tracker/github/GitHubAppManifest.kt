package loop.tracker.github

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import loop.api.TrackerError
import java.io.IOException
import java.net.URI
import java.net.URLEncoder

/**
 * op-07: GitHub's App manifest flow, which makes the GitHub App Loop posts as in a few clicks. The browser posts
 * [manifest] to [formUrl]; GitHub shows the filled form, makes the App and sends the browser back to the manifest's
 * `redirect_url` with a one time code, which [convert] trades for the App's id, slug, client id and private key
 * within the hour. Only github.com is covered: GitHub Enterprise has its own hosts.
 */
object GitHubAppManifest {
    /** The longest name GitHub takes for an App. */
    const val MAX_NAME: Int = 34

    /** GitHub's web host, where the form, the settings and the install page are. */
    const val WEB: String = "https://github.com"

    /** The App's homepage, required by the manifest, and the URL of its inactive webhook. */
    const val HOMEPAGE: String = "https://github.com/soulesidibe/Loop"

    /**
     * What Loop does with the App, and nothing more: issues, their comments and labels, pull requests and their reviews,
     * branches pushed over HTTPS and merges (contents), and the Actions runs and jobs it reads for CI. Metadata read
     * covers the repository, its rulesets and its blockers.
     */
    val PERMISSIONS: Map<String, String> =
        linkedMapOf(
            "issues" to "write",
            "pull_requests" to "write",
            "contents" to "write",
            "actions" to "read",
            "metadata" to "read",
        )

    /**
     * The manifest of a private App named [name], or no name when null, so GitHub's form asks for one: [PERMISSIONS], no
     * webhook and no event, and [redirectUrl], where GitHub sends the browser back with the code.
     */
    fun manifest(
        name: String?,
        redirectUrl: String,
    ): String =
        JsonObject(
            buildMap {
                name?.let { put("name", JsonPrimitive(it)) }
                put("url", JsonPrimitive(HOMEPAGE))
                put("hook_attributes", JsonObject(mapOf("url" to JsonPrimitive(HOMEPAGE), "active" to JsonPrimitive(false))))
                put("redirect_url", JsonPrimitive(redirectUrl))
                put("public", JsonPrimitive(false))
                put("default_permissions", JsonObject(PERMISSIONS.mapValues { JsonPrimitive(it.value) }))
                put("default_events", JsonArray(emptyList()))
            },
        ).toString()

    /** Where the browser posts the manifest: the App is made under [org], or under the signed in account when null. */
    fun formUrl(
        org: String?,
        state: String,
    ): String {
        val query = "state=${encode(state)}"
        return if (org == null) "$WEB/settings/apps/new?$query" else "$WEB/organizations/${encode(org)}/settings/apps/new?$query"
    }

    /** The page that lists the Apps of [org], or of the signed in account when null, where one is deleted. */
    fun settingsUrl(org: String?): String = if (org == null) "$WEB/settings/apps" else "$WEB/organizations/${encode(org)}/settings/apps"

    /** The page where the App [slug] is installed on a repository. */
    fun installUrl(slug: String): String = "$WEB/apps/$slug/installations/new"

    /** `loop-<owner>`, null when it is longer than [MAX_NAME]: GitHub's form then asks for a name. */
    fun defaultName(owner: String): String? = "loop-$owner".takeIf { it.length <= MAX_NAME }

    /** Why [name] cannot name an App, null when it can. */
    fun nameProblem(name: String): String? =
        when {
            name.isBlank() -> "the name of the App is empty"
            name.length > MAX_NAME -> "the name of the App has ${name.length} characters, over GitHub's limit of $MAX_NAME"
            else -> null
        }

    /** Whether the account [owner] is a person or an organization, `GET /users/{owner}` with no token. */
    suspend fun ownerKind(
        owner: String,
        transport: GitHubTransport,
        apiUrl: URI = GitHubTrackerSettings.DEFAULT_API_URL,
    ): OwnerKind {
        val url = URI("${apiUrl.toString().trimEnd('/')}/users/${encode(owner)}")
        val response = send(transport, "GET", url)
        if (response.status == NOT_FOUND) throw TrackerError.Status(NOT_FOUND, "GitHub has no account $owner")
        if (response.status != OK) throw TrackerError.Status(response.status, "GitHub did not say what kind of account $owner is")
        val type = (GitHubClient.parse(response.body, url) as? JsonObject)?.string("type")
        return if (type == ORGANIZATION) OwnerKind.Organization else OwnerKind.User
    }

    /**
     * The App GitHub made for the one time [code], `POST /app-manifests/{code}/conversions`, which needs no token. Its
     * failures name the status only: the code and GitHub's answer, which holds the App's secrets, are never shown.
     */
    suspend fun convert(
        code: String,
        transport: GitHubTransport,
        apiUrl: URI = GitHubTrackerSettings.DEFAULT_API_URL,
    ): CreatedApp {
        if (!CODE.matches(code)) throw TrackerError.Rejected("GitHub sent back a code Loop does not read. Nothing was sent")
        val url = URI("${apiUrl.toString().trimEnd('/')}/app-manifests/$code/conversions")
        val response = send(transport, "POST", url)
        if (response.status != CREATED) {
            throw TrackerError.Status(response.status, "GitHub did not give the new App for its code, a code works once and for an hour")
        }
        val json = GitHubClient.parse(response.body, url) as? JsonObject ?: throw TrackerError.Malformed("the new App")
        val slug = json.string("slug")?.takeIf { SLUG.matches(it) } ?: throw TrackerError.Malformed("the slug of the new App")
        val pem = json.string("pem") ?: throw TrackerError.Malformed("the private key of the new App")
        val key = GitHubAppKey.parse(pem) ?: throw TrackerError.Malformed("the private key of the new App")
        val owner = json["owner"] as? JsonObject
        return CreatedApp(
            id =
                (json["id"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull ?: throw TrackerError.Malformed(
                    "the id of the new App",
                ),
            slug = slug,
            name = json.string("name") ?: slug,
            clientId =
                json.string("client_id")?.takeIf { GitHubTrackerSettings.CLIENT_ID.matches(it) }
                    ?: throw TrackerError.Malformed("the client id of the new App"),
            owner = owner?.string("login") ?: throw TrackerError.Malformed("the owner of the new App"),
            htmlUrl = json.string("html_url") ?: "$WEB/apps/$slug",
            permissions = permissionsOf(json),
            key = key,
            pem = GitHubAppKey.oneLine(pem) ?: throw TrackerError.Malformed("the private key of the new App"),
        )
    }

    /**
     * Why Loop should not keep [app]: an owner other than [owner], when known, a permission of [PERMISSIONS] it lacks or
     * holds at a lower level, or a write or admin permission Loop did not ask for. An extra read permission, one GitHub
     * may add by itself, is kept. A browser can be led to Loop's callback with the code of someone else's App; this is
     * how Loop tells.
     */
    fun problems(
        app: CreatedApp,
        owner: String?,
    ): List<String> =
        buildList {
            if (owner != null && !app.owner.equals(owner, ignoreCase = true)) {
                add("it belongs to ${app.owner}, not to $owner, so it cannot be installed on the repository of the workflow")
            }
            if (missing(app.permissions).isNotEmpty() || extra(app.permissions).isNotEmpty()) {
                val given =
                    app.permissions.entries
                        .joinToString(", ") { "${it.key} ${it.value}" }
                        .ifEmpty { "none" }
                add("its permissions are $given, not the ones Loop asked for")
            }
        }

    /** The [PERMISSIONS] that [granted] lacks, or holds at a lower level. */
    fun missing(granted: Map<String, String>): Map<String, String> =
        PERMISSIONS.filter { (name, level) -> rank(granted[name]) < rank(level) }

    /** The write and admin permissions of [granted] that Loop does not ask for. */
    fun extra(granted: Map<String, String>): Map<String, String> =
        granted.filter { (name, level) -> name !in PERMISSIONS && rank(level) > rank(READ) }

    /** The `permissions` of the App [json], by name. */
    internal fun permissionsOf(json: JsonObject): Map<String, String> =
        (json["permissions"] as? JsonObject)
            ?.mapNotNull { (name, level) -> (level as? JsonPrimitive)?.takeIf { it.isString }?.let { name to it.content } }
            ?.toMap()
            .orEmpty()

    private suspend fun send(
        transport: GitHubTransport,
        method: String,
        url: URI,
    ): GitHubResponse {
        val headers =
            mapOf(
                "Accept" to "application/vnd.github+json",
                "X-GitHub-Api-Version" to GitHubClient.API_VERSION,
                "User-Agent" to GitHubClient.USER_AGENT,
            )
        return try {
            transport.send(method, url, headers, null)
        } catch (e: IOException) {
            throw TrackerError.Unavailable(IOException("GitHub cannot be reached"))
        }
    }

    private fun encode(text: String): String = URLEncoder.encode(text, Charsets.UTF_8)

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    /** A permission level's order: none, read, write, admin; an unknown level counts as admin, the most. */
    private fun rank(level: String?): Int =
        when (level?.lowercase()) {
            null -> 0
            READ -> 1
            "write" -> 2
            else -> 3
        }

    /** What kind of account owns a repository. */
    enum class OwnerKind { User, Organization }

    private const val OK = 200
    private const val CREATED = 201
    private const val NOT_FOUND = 404
    internal const val ORGANIZATION = "Organization"
    private const val READ = "read"

    /** A manifest code as GitHub gives it, which goes in a path. */
    private val CODE = Regex("[A-Za-z0-9_-]{1,200}")

    /** An App slug, which goes in a keychain service, a file name and URLs. */
    internal val SLUG = Regex("[a-z0-9][a-z0-9-]{0,99}")
}

/** op-07: the App GitHub made from Loop's manifest. [toString] never shows the private key. */
class CreatedApp(
    val id: Long,
    val slug: String,
    val name: String,
    val clientId: String,
    val owner: String,
    val htmlUrl: String,
    val permissions: Map<String, String>,
    val key: GitHubAppKey,
    /** The private key on one line, with no header and no line break, as Loop's keychain stores it. */
    val pem: String,
) {
    override fun toString(): String = "CreatedApp(slug=$slug, clientId=$clientId, owner=$owner)"
}
