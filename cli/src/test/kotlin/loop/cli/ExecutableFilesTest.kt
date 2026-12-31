package loop.cli

import org.junit.jupiter.api.io.TempDir
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ExecutableFilesTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `an executable file starts while a handle that wrote it is still open`() {
        val script = root.resolve("script")
        script.writeText("#!/bin/sh\necho started\n")
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"))

        FileOutputStream(script.toFile(), true).use {
            // What a test met now and then: the handle keeps Linux from starting the file.
            if (System.getProperty("os.name") == "Linux") {
                assertContains(assertFailsWith<IOException> { start(script) }.message.orEmpty(), "Text file busy")
            }

            script.makeExecutable("rwx------")

            assertEquals("started\n", start(script))
        }
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(script)))
        assertEquals(listOf(script), Files.list(root).use { it.toList() })
    }

    private fun start(script: Path): String =
        ProcessBuilder(script.toString())
            .start()
            .inputStream
            .bufferedReader()
            .readText()
}
