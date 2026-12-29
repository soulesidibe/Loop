package loop.api

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class HostGitTest {
    private val root: Path = createTempDirectory(Path.of("build/tmp").createDirectories(), "host-git").toRealPath()
    private val usrBin: Path = root.resolve("usr/bin").createDirectories()
    private val launcher: Path = tool(usrBin.resolve("git"))
    private val developerDir: Path = root.resolve("Developer")
    private val real: Path = tool(developerDir.resolve("usr/bin").createDirectories().resolve("git"))
    private val brew: Path = root.resolve("brew/bin").createDirectories()

    private fun tool(path: Path): Path {
        path.writeText("#!/bin/sh\n")
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwxr-xr-x"))
        return path
    }

    private fun path(vararg folders: Path): String = folders.joinToString(File.pathSeparator)

    @Test
    fun `host side git is the real git by its absolute path when the first git of the PATH is the launcher`() {
        assertEquals(real.toString(), HostGit.command(path(root.resolve("empty"), usrBin), launcher) { real })
        assertEquals(real, HostGit.binary(launcher, launcher) { real })
    }

    @Test
    fun `the launcher reached through a link is still the launcher`() {
        val linked = root.resolve("linked").createDirectories()
        Files.createSymbolicLink(linked.resolve("git"), launcher)
        assertEquals(real.toString(), HostGit.command(path(linked, usrBin), launcher) { real })
    }

    @Test
    fun `another git earlier on the PATH starts by its name, and the developer folder is not asked`() {
        tool(brew.resolve("git"))
        assertEquals(HostGit.NAME, HostGit.command(path(brew, usrBin), launcher) { error("not asked") })
        assertEquals(brew.resolve("git"), HostGit.binary(brew.resolve("git"), launcher) { error("not asked") })
    }

    @Test
    fun `git starts by its name when the PATH holds none, or the developer folder holds none`() {
        assertEquals(HostGit.NAME, HostGit.command(path(brew), launcher) { real })
        assertEquals(HostGit.NAME, HostGit.command("", launcher) { real })
        assertEquals(HostGit.NAME, HostGit.command(path(usrBin), launcher) { null })
        assertEquals(launcher, HostGit.binary(launcher, launcher) { null })
    }

    @Test
    fun `the git of a developer folder is its usr bin git, and only a file that can run`() {
        assertEquals(real, HostGit.gitIn("$developerDir\n"))
        assertNull(HostGit.gitIn(root.resolve("no-developer").toString()))
        assertNull(HostGit.gitIn("Developer"))
        assertNull(HostGit.gitIn(""))
        assertNull(HostGit.gitIn(null))
    }

    @Test
    fun `a host whose xcode-select names no git says so in one line, and a host without xcode-select says nothing`() {
        val select = tool(usrBin.resolve("xcode-select"))
        val said = mutableListOf<String>()
        assertEquals(real, HostGit.selectedGit(select, { "$developerDir\n" }, said::add))
        assertEquals(emptyList(), said)
        assertNull(HostGit.selectedGit(root.resolve("no-select"), { error("not asked") }, said::add))
        assertEquals(emptyList(), said)
        assertNull(HostGit.selectedGit(select, { null }, said::add))
        assertNull(HostGit.selectedGit(select, { root.resolve("no-developer").toString() }, said::add))
        assertEquals(2, said.size, "$said")
        val line = "loop: $select names no developer folder with a git, host side git starts as the launcher /usr/bin/git"
        assertEquals(true, said.all { it.startsWith(line) }, "$said")
    }

    @Test
    fun `on this host the command is the name, or an absolute path of a file that is not the launcher`() {
        val command = HostGit.command()
        if (command == HostGit.NAME) return
        val binary = Path.of(command)
        assertEquals(true, binary.isAbsolute && Files.isExecutable(binary), "$command is an absolute path that can run")
        assertEquals(false, binary.toRealPath() == Path.of("/usr/bin/git"), "$command is not the launcher")
    }
}
