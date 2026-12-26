package loop.resource.ios

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.getPosixFilePermissions
import kotlin.io.path.moveTo
import kotlin.io.path.readText
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** [BuildProducts] with the real `sandbox-exec`, over a folder that changes after Loop listed it. */
@EnabledOnOs(OS.MAC)
class BuildProductsTest {
    @TempDir
    lateinit var temp: Path

    private val root by lazy { temp.toRealPath() }
    private val folder by lazy { root.resolve("Products").createDirectories() }
    private val target by lazy { root.resolve("stage") }
    private val outside by lazy { root.resolve("outside").createDirectories().also { it.resolve("file").writeText("outside") } }
    private val products by lazy { BuildProducts(folder, BuildProducts.SANDBOX_EXEC) { 30.seconds } }

    private fun app(): Path {
        assumeTrue(canConfine, "runs in a sandbox")
        val app = folder.resolve("App.app")
        app
            .resolve("data")
            .createDirectories()
            .resolve("file")
            .writeText("inside")
        app.resolve("App").also { it.writeText("#!/bin/sh\n") }.setPosixFilePermissions(PosixFilePermissions.fromString("rwxr-xr-x"))
        return app
    }

    @Test
    fun `a copy keeps the files, the modes and the links as links`() {
        val app = app()
        Files.createSymbolicLink(app.resolve("link"), Path.of("data/file"))

        products.copy(listOf(app), target)

        val copy = target.resolve("App.app")
        assertEquals("inside", copy.resolve("data/file").readText())
        assertEquals("rwxr-xr-x", PosixFilePermissions.toString(copy.resolve("App").getPosixFilePermissions()))
        assertEquals(Path.of("data/file"), Files.readSymbolicLink(copy.resolve("link")))
    }

    @Test
    fun `a folder that became a link out of the products is neither read nor emptied`() {
        val app = app()
        app.resolve("data").moveTo(app.resolve("old"))
        Files.createSymbolicLink(app.resolve("data"), outside)

        val read = assertFailsWith<IOException> { products.copy(listOf(app.resolve("data/file")), target) }
        assertContains(read.message.orEmpty(), "Operation not permitted")
        assertFalse(target.resolve("file").exists())
        assertFailsWith<IOException> { products.delete(listOf(app.resolve("data/file"))) }
        assertTrue(outside.resolve("file").exists())
    }

    @Test
    fun `a bundle that became a link is refused, wherever it leads`() {
        val app = app()
        app.moveTo(folder.resolve("Other.app"))
        Files.createSymbolicLink(app, Path.of("Other.app"))

        assertContains(assertFailsWith<IOException> { products.copy(listOf(app), target) }.message.orEmpty(), "App.app is a link")
    }

    @Test
    fun `Loop can delete the copy of a read only folder`() {
        val data = app().resolve("data")
        data.setPosixFilePermissions(PosixFilePermissions.fromString("r-xr-xr-x"))
        try {
            products.copy(listOf(data.parent), target)
        } finally {
            data.setPosixFilePermissions(PosixFilePermissions.fromString("rwxr-xr-x"))
        }

        Files.delete(target.resolve("App.app/data/file"))
    }

    @Test
    fun `the products folder itself may become a link too`() {
        app()
        folder.moveTo(root.resolve("moved"))
        Files.createSymbolicLink(folder, outside)

        assertFailsWith<IOException> { products.copy(listOf(folder.resolve("file")), target) }
        assertFailsWith<IOException> { products.delete(listOf(folder.resolve("file"))) }
        assertFalse(target.resolve("file").exists())
        assertTrue(outside.resolve("file").exists())
    }

    @Test
    fun `a pipe in the products fails the copy and blocks nothing`() {
        val app = app()
        assertEquals(0, ProcessBuilder("/usr/bin/mkfifo", "${app.resolve("pipe")}").start().waitFor())

        assertContains(assertFailsWith<IOException> { products.copy(listOf(app), target) }.message.orEmpty(), "hold pipe, which is no file")
    }

    @Test
    fun `delete removes files of the products, more than one command takes`() {
        app()
        val files = List(250) { folder.resolve("App_$it.xctestrun").also { file -> file.writeText("old") } }

        products.delete(files)

        assertTrue(files.none { it.exists() })
        assertTrue(folder.resolve("App.app").exists())
    }
}
