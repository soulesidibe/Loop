package loop.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import loop.core.secrets.KeychainReference
import loop.tracker.github.GitHubTrackerSettings
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.Path
import kotlin.io.path.extension
import kotlin.io.path.getLastModifiedTime

/** What Loop notes of a GitHub App it set up. It holds no secret: [key] says where the key is, never what it is. */
internal class SavedGitHubApp(
    val slug: String,
    val clientId: String,
    val owner: String,
    val key: StoredKey,
)

/**
 * Loop-641: the notes of the GitHub Apps set up on this machine, one `<slug>.json` of mode 0600 each in [folder],
 * `LOOP_HOME/github-apps`, so `loop init` can offer an App again in another project. A link is never followed, and a note
 * Loop cannot read counts as none.
 */
internal class SavedGitHubApps(
    private val folder: Path,
) {
    /** Writes the note of [app] in one move, in place of the one it had. */
    fun save(app: SavedGitHubApp) {
        keyFolder(folder)
        if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) throw IOException("$folder is a link")
        val place =
            when (val key = app.key) {
                is StoredKey.InKeychain -> KEYCHAIN to key.service
                is StoredKey.InFile -> FILE to key.file.toString()
            }
        val fields = mapOf(SLUG to app.slug, CLIENT_ID to app.clientId, OWNER to app.owner, place)
        val mode = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
        val written = Files.createTempFile(folder, ".app-", ".tmp", mode)
        try {
            Files.writeString(written, JsonObject(fields.mapValues { JsonPrimitive(it.value) }).toString() + "\n")
            Files.move(written, folder.resolve("${app.slug}.json"), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(written)
        }
    }

    /** Every note, the newest first. */
    fun all(): List<SavedGitHubApp> = files("json").mapNotNull(::read)

    /** Every key file, noted or not, the newest first. */
    fun keyFiles(): List<Path> = files("pem")

    private fun files(extension: String): List<Path> =
        try {
            if (!Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) {
                emptyList()
            } else {
                Files.list(folder).use { all ->
                    all
                        .toList()
                        .filter { it.extension == extension && Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }
                        .sortedByDescending { it.getLastModifiedTime() }
                }
            }
        } catch (e: IOException) {
            emptyList()
        }

    private fun read(file: Path): SavedGitHubApp? {
        val json =
            try {
                Json.parseToJsonElement(Files.readString(file)) as? JsonObject
            } catch (e: IOException) {
                null
            } catch (e: IllegalArgumentException) {
                null
            } ?: return null

        fun text(name: String): String? = (json[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val key =
            text(KEYCHAIN)?.takeIf(KeychainReference::isService)?.let { StoredKey.InKeychain(it) }
                ?: text(FILE)?.let { runCatching { Path(it) }.getOrNull() }?.takeIf { it.isAbsolute }?.let { StoredKey.InFile(it) }
                ?: return null
        return SavedGitHubApp(
            slug = text(SLUG) ?: return null,
            clientId = text(CLIENT_ID)?.takeIf { GitHubTrackerSettings.CLIENT_ID.matches(it) } ?: return null,
            owner = text(OWNER) ?: return null,
            key = key,
        )
    }

    private companion object {
        const val SLUG = "slug"
        const val CLIENT_ID = "client_id"
        const val OWNER = "owner"
        const val KEYCHAIN = "keychain_service"
        const val FILE = "key_file"
    }
}
