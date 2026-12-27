package loop.cli

import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** Loop-641: the notes of the GitHub Apps of this machine, and the login that `gh` gives. */
class SavedGitHubAppsTest {
    @TempDir
    lateinit var root: Path

    private val folder by lazy { root.resolve("github-apps") }

    private fun app(
        slug: String,
        key: StoredKey,
    ) = SavedGitHubApp(slug, "Iv23liExample", "octocat", key)

    @Test
    fun `a note is read back with the place of its key, a second note replaces it, and only the user reads it`() {
        val saved = SavedGitHubApps(folder)
        saved.save(app("loop-octocat", StoredKey.InKeychain("github-app-loop-octocat")))
        saved.save(app("loop-octocat", StoredKey.InFile(folder.resolve("loop-octocat-2.pem"))))

        val read = saved.all().single()
        assertEquals("loop-octocat", read.slug)
        assertEquals("Iv23liExample", read.clientId)
        assertEquals("octocat", read.owner)
        assertEquals(folder.resolve("loop-octocat-2.pem"), (read.key as StoredKey.InFile).file)
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(folder)))
        val file = Files.list(folder).use { it.toList() }.single()
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
    }

    @Test
    fun `a link and a note that is not whole count as none, and a link is never written through`() {
        val outside = root.resolve("outside.json").also { it.writeText("kept") }
        folder.createDirectories()
        folder.resolve("broken.json").writeText("{")
        folder.resolve("partial.json").writeText("""{"slug":"loop-octocat","client_id":"Iv23liExample"}""")
        folder.resolve("relative.json").writeText("""{"slug":"a","client_id":"Iv23","owner":"b","key_file":"a.pem"}""")
        Files.createSymbolicLink(folder.resolve("loop-octocat.json"), outside)
        val saved = SavedGitHubApps(folder)
        assertEquals(emptyList(), saved.all().map { it.slug })

        saved.save(app("loop-octocat", StoredKey.InKeychain("github-app-loop-octocat")))

        assertEquals("kept", outside.readText())
        assertEquals(listOf("loop-octocat"), saved.all().map { it.slug })
        val linked = Files.createSymbolicLink(root.resolve("linked"), folder)
        assertEquals(emptyList(), SavedGitHubApps(linked).all())
        assertFailsWith<IOException> { SavedGitHubApps(linked).save(app("x", StoredKey.InKeychain("github-app-x"))) }
    }

    /** The login that `gh` gives, when `gh` is a script that runs [body]. */
    private fun login(body: String): String? {
        val bin = root.resolve("bin").createDirectories()
        bin.resolve("gh").also {
            it.writeText("#!/bin/sh\n$body\n")
            it.setPosixFilePermissions(PosixFilePermissions.fromString("rwx------"))
        }
        val env = mapOf("PATH" to "$bin:/usr/bin:/bin", "HOME" to root.toString())
        return ghLogin(Host(env, launcherProperty = null, userHome = root.toString(), workingDir = root))
    }

    @Test
    fun `the login comes from gh on github_com, and there is none when gh fails`() {
        assertEquals("octocat", login("[ \"\$*\" = 'api user --hostname github.com --jq .login' ] && echo octocat"))
        assertNull(login("echo 'not signed in' >&2; exit 4"))
    }
}
