package loop.runner.process

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals

class ExecutableLookupTest {
    private val dir: Path = createTempDirectory("loop-executable-lookup").toRealPath()

    @Test
    fun `resolves a symlinked program on PATH to both its link path and real path`() {
        val binDir = dir.resolve("bin").createDirectories()
        val versionsDir = dir.resolve("versions").createDirectories()
        val target = makeExecutable(versionsDir.resolve("2.1.330"))
        val link = Files.createSymbolicLink(binDir.resolve("claude"), target)
        val workspace = dir.resolve("ws").createDirectories()

        val resolved = resolveExecutable("claude", mapOf("PATH" to binDir.toString()), workspace)

        assertEquals(listOf(link.toAbsolutePath().normalize(), target.toRealPath()), resolved)
    }

    @Test
    fun `skips relative PATH entries and resolves from later absolute entries`() {
        val workspace = dir.resolve("ws").createDirectories()
        val relDir = workspace.resolve("rel-bin").createDirectories()
        makeExecutable(relDir.resolve("claude"))
        val absDir = dir.resolve("abs-bin").createDirectories()
        val absClaude = makeExecutable(absDir.resolve("claude"))

        val resolved = resolveExecutable("claude", mapOf("PATH" to "rel-bin:./rel-bin:$absDir"), workspace)

        assertEquals(listOf(absClaude.toAbsolutePath().normalize(), absClaude.toRealPath()).distinct(), resolved)
        assertEquals(emptyList(), resolveExecutable("claude", mapOf("PATH" to "rel-bin:./rel-bin"), workspace))
    }

    @Test
    fun `returns no paths for a missing, non executable, or blank program`() {
        val workspace = dir.resolve("ws").createDirectories()
        val binDir = dir.resolve("bin").createDirectories()
        binDir.resolve("not-exec").writeText("#!/bin/sh\n")
        val emptyDir = dir.resolve("empty").createDirectories()

        assertEquals(emptyList(), resolveExecutable("missing", mapOf("PATH" to "$binDir:$emptyDir"), workspace))
        assertEquals(emptyList(), resolveExecutable("not-exec", mapOf("PATH" to binDir.toString()), workspace))
        assertEquals(emptyList(), resolveExecutable("   ", mapOf("PATH" to binDir.toString()), workspace))
        assertEquals(emptyList(), resolveExecutable("claude", emptyMap(), workspace))
    }

    @Test
    fun `resolves a program containing a slash against the workspace and deduplicates non symlinks`() {
        val workspace = dir.resolve("ws").createDirectories()
        val localBin = workspace.resolve("tools").createDirectories()
        val direct = makeExecutable(localBin.resolve("claude"))

        assertEquals(listOf(direct.toRealPath()), resolveExecutable("./tools/claude", emptyMap(), workspace))
        assertEquals(listOf(direct.toRealPath()), resolveExecutable(direct.toString(), emptyMap(), workspace))
    }

    private fun makeExecutable(path: Path): Path {
        path.writeText("#!/bin/sh\n")
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwxr-xr-x"))
        return path
    }
}
