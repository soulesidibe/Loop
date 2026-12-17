package loop.store

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * op-15 (absorbs #454): the native library of sqlite-jdbc is copied once under `<LOOP_HOME>/native/<version>/`, so a
 * later command loads that copy instead of extracting the library again, and a Loop home it cannot write leaves
 * sqlite-jdbc's own loader in place.
 */
class SqliteNativeLibraryTest {
    @TempDir
    lateinit var tmp: Path

    @Test
    fun `the library is copied once under the version folder and the copy is reused`() {
        val home = Files.createDirectories(tmp.resolve("loop-home"))

        val first = assertNotNull(SqliteNativeLibrary.cachedCopy(home))

        assertEquals(home.resolve("native").resolve(SqliteNativeLibrary.version()), first.parent)
        assertEquals(SqliteNativeLibrary.libraryName(), first.fileName.toString())
        val bundled = assertNotNull(SqliteNativeLibrary.bundled()).use { it.readBytes() }
        assertContentEquals(bundled, Files.readAllBytes(first))
        val old = FileTime.fromMillis(1_000_000L)
        Files.setLastModifiedTime(first, old)

        val second = SqliteNativeLibrary.cachedCopy(home)

        assertEquals(first, second)
        assertEquals(old, Files.getLastModifiedTime(first), "the copy is reused, not written again")
        assertEquals(listOf(first.fileName.toString()), Files.list(first.parent).use { s -> s.map { it.fileName.toString() }.toList() })
    }

    @Test
    fun `a Loop home that cannot be written gives no copy and throws nothing`() {
        val home = Files.createDirectories(tmp.resolve("read-only-home"))
        Files.setPosixFilePermissions(home, PosixFilePermissions.fromString("r-xr-xr-x"))
        try {
            assertNull(SqliteNativeLibrary.cachedCopy(home))
            assertFalse(Files.exists(home.resolve("native")))
        } finally {
            Files.setPosixFilePermissions(home, PosixFilePermissions.fromString("rwxr-xr-x"))
        }
    }

    @Test
    fun `the loader properties point at the copy, and a path already set is left alone`() {
        val home = Files.createDirectories(tmp.resolve("loop-home"))
        val properties = mutableMapOf<String, String>()

        SqliteNativeLibrary.prepare(home, properties)

        val copy = assertNotNull(SqliteNativeLibrary.cachedCopy(home))
        assertEquals(copy.parent.toString(), properties[SqliteNativeLibrary.PATH_PROPERTY])
        assertEquals(copy.fileName.toString(), properties[SqliteNativeLibrary.NAME_PROPERTY])

        val set = mutableMapOf(SqliteNativeLibrary.PATH_PROPERTY to "/elsewhere")
        val other = Files.createDirectories(tmp.resolve("other-home"))
        SqliteNativeLibrary.prepare(other, set)
        assertEquals(mapOf(SqliteNativeLibrary.PATH_PROPERTY to "/elsewhere"), set)
        assertFalse(Files.exists(other.resolve("native")), "nothing is copied when the path is already set")
    }

    @Test
    fun `a missing Loop home is not created`() {
        val home = tmp.resolve("missing")
        val properties = mutableMapOf<String, String>()

        SqliteNativeLibrary.prepare(home, properties)

        assertTrue(properties.isEmpty())
        assertFalse(Files.exists(home))
    }
}
