package loop.store

import org.sqlite.SQLiteJDBCLoader
import org.sqlite.util.LibraryLoaderUtil
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * The native library of sqlite-jdbc, copied once under `<LOOP_HOME>/native/<sqlite-jdbc version>/` (op-15, absorbs
 * #454). By default sqlite-jdbc extracts its library to a temporary file, loads it and deletes it on every start of
 * the JVM, about 2 seconds of each command that opens the store. Once the copy exists, [prepare] points sqlite-jdbc's
 * loader at it through [PATH_PROPERTY] and [NAME_PROPERTY], so a later command loads it as it is.
 *
 * The copy is written to a temporary file of the version folder, then renamed in place, so a second process copying
 * at the same moment never loads a half written file. A Loop home that is missing, or that cannot be written, leaves
 * the properties unset and sqlite-jdbc's own loader does what it always did.
 */
internal object SqliteNativeLibrary {
    const val PATH_PROPERTY: String = "org.sqlite.lib.path"
    const val NAME_PROPERTY: String = "org.sqlite.lib.name"

    private const val NATIVE_DIR = "native"

    /** The version of sqlite-jdbc, which names the folder of the copy, so an upgrade never loads an older library. */
    fun version(): String = SQLiteJDBCLoader.getVersion()

    /** The file name of the library for this OS, such as `libsqlitejdbc.dylib`. */
    fun libraryName(): String = LibraryLoaderUtil.getNativeLibName()

    /** The library sqlite-jdbc bundles for this OS and architecture, null when it bundles none. */
    fun bundled(): InputStream? =
        SQLiteJDBCLoader::class.java.getResourceAsStream("${LibraryLoaderUtil.getNativeLibResourcePath()}/${libraryName()}")

    /**
     * Sets [PATH_PROPERTY] and [NAME_PROPERTY] in [properties] to the copy under [loopHome], made when missing, unless
     * [PATH_PROPERTY] is already set, by the operator or an earlier open of this JVM. A [loopHome] that does not exist
     * is not created, and any failure leaves [properties] as they were.
     */
    fun prepare(
        loopHome: Path,
        properties: MutableMap<String, String> = SystemProperties,
    ) {
        if (properties[PATH_PROPERTY] != null || !Files.isDirectory(loopHome)) return
        val copy = cachedCopy(loopHome) ?: return
        properties[PATH_PROPERTY] = copy.parent.toString()
        properties[NAME_PROPERTY] = copy.fileName.toString()
    }

    /**
     * The copy of the library under [loopHome], written when missing, null when the library is not bundled or the
     * copy cannot be written. Never throws.
     */
    fun cachedCopy(loopHome: Path): Path? =
        try {
            val dir = loopHome.resolve(NATIVE_DIR).resolve(version())
            val target = dir.resolve(libraryName())
            if (Files.isRegularFile(target) && Files.size(target) > 0) {
                target
            } else {
                bundled()?.use { input ->
                    Files.createDirectories(dir)
                    val temp = Files.createTempFile(dir, ".${libraryName()}", ".tmp")
                    try {
                        Files.copy(input, temp, StandardCopyOption.REPLACE_EXISTING)
                        Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                    } finally {
                        Files.deleteIfExists(temp)
                    }
                    target
                }
            }
        } catch (e: IOException) {
            null
        } catch (e: SecurityException) {
            null
        }

    /** The JVM's system properties as a map, which sqlite-jdbc's loader reads. */
    private object SystemProperties : AbstractMutableMap<String, String>() {
        override fun put(
            key: String,
            value: String,
        ): String? = System.setProperty(key, value)

        override fun get(key: String): String? = System.getProperty(key)

        override val entries: MutableSet<MutableMap.MutableEntry<String, String>>
            get() = throw UnsupportedOperationException("the system properties are only read and set one by one")
    }
}
