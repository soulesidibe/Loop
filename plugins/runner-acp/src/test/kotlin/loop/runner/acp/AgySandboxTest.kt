package loop.runner.acp

import loop.api.FakeRunnerSandbox
import loop.runner.process.resolveExecutable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * m5-22a: the temporary folder of a sandboxed `agy` process is writable by the process, and Loop removes it as the
 * owner, so its removal never follows a link the process planted there (the merge risk review of PR #243), and the
 * folders a crashed Loop left behind are swept.
 */
class AgySandboxTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun `removing the temporary folder removes the links in it, never what they point to`() {
        val victim = victim("victim")
        val victimFile = dir.resolve("victim-file").also { it.writeText("keep") }
        val box = sandbox()
        val process = box.process()
        Files.createSymbolicLink(process.temp.resolve("dir-link"), victim)
        Files.createSymbolicLink(process.temp.resolve("file-link"), victimFile)
        val nested = process.temp.resolve("a/b").createDirectories()
        Files.createSymbolicLink(nested.resolve("deep-link"), victim)
        nested.resolve("own").writeText("the process's own file")

        assertNull(process.delete())

        assertFalse(Files.exists(process.temp, java.nio.file.LinkOption.NOFOLLOW_LINKS), "${process.temp} is left")
        assertEquals("keep", victim.resolve("keep").readText())
        assertEquals("keep", victim.resolve("inner/keep").readText())
        assertEquals("keep", victimFile.readText())
    }

    @Test
    fun `a temporary folder replaced by a link is refused, only the link goes`() {
        val victim = victim("victim")
        val process = sandbox().process()
        Files.delete(process.temp)
        Files.createSymbolicLink(process.temp, victim)

        val refused = process.delete()

        assertNotNull(refused, "a link in place of the temporary folder is reported")
        assertTrue("is a link" in refused, refused)
        assertFalse(Files.exists(process.temp, java.nio.file.LinkOption.NOFOLLOW_LINKS), "the link ${process.temp} is left")
        assertEquals("keep", victim.resolve("keep").readText())
        assertEquals("keep", victim.resolve("inner/keep").readText())
    }

    @Test
    fun `a process's temporary folder is named after the Loop process that made it`() {
        val process = sandbox().process()

        val name = process.temp.fileName.toString()
        assertTrue(name.startsWith(AgySandbox.TEMP_PREFIX + ProcessHandle.current().pid() + "-"), name)
    }

    @Test
    fun `the sweep removes the temporary folders of dead Loop processes, without following links, and keeps the live ones`() {
        val victim = victim("victim")
        val temp = dir.resolve("tmp").createDirectories()
        val dead = temp.resolve("${AgySandbox.TEMP_PREFIX}111-1").createDirectories()
        Files.createSymbolicLink(dead.resolve("link"), victim)
        val unnamed = temp.resolve("${AgySandbox.TEMP_PREFIX}1234567").createDirectories()
        val alive = temp.resolve("${AgySandbox.TEMP_PREFIX}222-1").createDirectories()
        val other = temp.resolve("loop-claude-issue-1").createDirectories()
        val linked = temp.resolve("${AgySandbox.TEMP_PREFIX}333-1")
        Files.createSymbolicLink(linked, victim)

        val errors = AgySandbox.sweepStale(temp, isPidAlive = { it == 222L })

        assertEquals(emptyList(), errors)
        assertFalse(dead.exists(), "$dead is left")
        assertFalse(unnamed.exists(), "$unnamed is left")
        assertTrue(alive.exists(), "$alive of a live process is removed")
        assertTrue(other.exists(), "$other is not agy's")
        assertTrue(Files.isSymbolicLink(linked), "$linked is not a folder of agy's, left alone")
        assertEquals("keep", victim.resolve("keep").readText())
        assertEquals("keep", victim.resolve("inner/keep").readText())
    }

    @Test
    fun `m5-22b a temporary folder of another preset is moved aside under a loop name before its walk, and a crash's leftover is swept`() {
        val tmp = dir.resolve("tmp").createDirectories()
        val process = sandbox().process()
        process.temp
            .resolve("a")
            .createDirectories()
            .resolve("own")
            .writeText("own")
        val leftover = tmp.resolve("${AgySandbox.GONE_PREFIX}1a2b3c4d").createDirectories()
        Files.createSymbolicLink(leftover.resolve("link"), victim("victim"))

        assertNull(process.delete())
        val errors = AgySandbox.sweepStale(tmp, isPidAlive = { true })

        assertEquals(emptyList(), errors)
        assertEquals(emptyList(), Files.list(tmp).use { it.toList() })
        assertEquals("keep", dir.resolve("victim/keep").readText())
        assertTrue(AgySandbox.GONE_PREFIX.startsWith("loop"), "every profile denies the loop names of the temporary folder")
    }

    @Test
    fun `resolveExecutable uses the agent PATH, skips relative PATH entries, and returns both link and real path`() {
        val hostBin = dir.resolve("host-bin").createDirectories()
        val agentBin = dir.resolve("agent-bin").createDirectories()
        val targetDir = dir.resolve("versions/1.5.26").createDirectories()
        val hostAgy = makeExecutable(hostBin.resolve("agy"))
        val realAgy = makeExecutable(targetDir.resolve("agy"))
        val linkedAgy = Files.createSymbolicLink(agentBin.resolve("agy"), realAgy)
        val workspace = dir.resolve("ws").createDirectories()
        val relDir = workspace.resolve("rel-bin").createDirectories()
        makeExecutable(relDir.resolve("agy"))

        // Relative PATH entry is skipped; symlink resolves to both linked path and real target.
        val resolved = resolveExecutable("agy", mapOf("PATH" to "rel-bin:$agentBin:$hostBin"), workspace)

        assertEquals(listOf(linkedAgy.toAbsolutePath().normalize(), realAgy.toRealPath()), resolved)
        assertTrue(hostAgy.exists())
        assertEquals(emptyList(), resolveExecutable("agy", mapOf("PATH" to "rel-bin:${dir.resolve("empty")}"), workspace))
        assertEquals(
            listOf(hostAgy.toAbsolutePath().normalize(), hostAgy.toRealPath()).distinct(),
            resolveExecutable(hostAgy.toString(), emptyMap(), workspace),
        )
    }

    @Test
    fun `HOSTS declares the agy 1_5_26 endpoints for the network proxy`() {
        assertEquals(
            listOf(
                "cloudcode-pa.googleapis.com",
                "daily-cloudcode-pa.googleapis.com",
                "oauth2.googleapis.com",
                "www.googleapis.com",
                "aicode.googleapis.com",
                "lh3.googleusercontent.com",
            ),
            AgySandbox.HOSTS,
        )
    }

    private fun makeExecutable(path: Path): Path {
        path.writeText("#!/bin/sh\n")
        Files.setPosixFilePermissions(
            path,
            java.nio.file.attribute.PosixFilePermissions
                .fromString("rwxr-xr-x"),
        )
        return path
    }

    private fun sandbox(): AgySandbox =
        AgySandbox(
            FakeRunnerSandbox(dir.resolve("loop-home").createDirectories()),
            reviewer = false,
            tempRoot = dir.resolve("tmp").createDirectories(),
        )

    /** An owner's folder a process must not get removed: a file and a nested file. */
    private fun victim(name: String): Path {
        val victim = dir.resolve(name).createDirectories()
        victim.resolve("keep").writeText("keep")
        victim
            .resolve("inner")
            .createDirectories()
            .resolve("keep")
            .writeText("keep")
        return victim
    }
}
