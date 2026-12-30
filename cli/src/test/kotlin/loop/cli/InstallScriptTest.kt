package loop.cli

import loop.api.ProjectId
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteRecursively
import kotlin.io.path.exists
import kotlin.io.path.isSymbolicLink
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readBytes
import kotlin.io.path.readSymbolicLink
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * `install.sh` (r1-04, #238), run with `sh` against a fake release served from `file://`: the build of this checkout,
 * `cli/build/install/loop`, packed as the platform archive of this machine for two versions, with no `runtime/`, so
 * the launcher runs on the test's `JAVA_HOME`. A stub `gh` stands first on the `PATH`, so a real one never checks
 * the fake archives.
 */
class InstallScriptTest {
    @TempDir
    lateinit var root: Path

    private val fixture by lazy { LoopFixture(root) }
    private val home: Path get() = fixture.homeDir
    private val loopHome: Path get() = fixture.loopHome
    private val stubBin: Path by lazy { root.resolve("stub-bin").createDirectories() }
    private val ghLog: Path by lazy { root.resolve("gh.log") }
    private val binLink: Path get() = home.resolve(".local/bin/loop")
    private val current: Path get() = loopHome.resolve("current")
    private val profile: Path get() = home.resolve(".zshrc")

    /** A stub `gh` that logs each call: `auth status` exits [auth], `attestation verify` exits [verify]. */
    private fun stubGh(
        auth: Int = 0,
        verify: Int = 0,
    ) {
        val gh = stubBin.resolve("gh")
        gh.writeText(
            """
            |#!/bin/sh
            |echo "${'$'}*" >> '$ghLog'
            |case "${'$'}1 ${'$'}2" in
            |    "auth status") exit $auth ;;
            |    "attestation verify") exit $verify ;;
            |esac
            |exit 0
            |
            """.trimMargin(),
        )
        Files.setPosixFilePermissions(gh, PosixFilePermissions.fromString("rwxr-xr-x"))
    }

    /**
     * The env of every process here: the fixture's launcher env, without the test CDS archive, which only matches the
     * jars of `cli/build/install/loop`, and without `ZDOTDIR`, so the profile is `~/.zshrc`.
     */
    private fun isolate(env: MutableMap<String, String>) {
        fixture.launcherEnv(env, cds = false)
        env.remove("ZDOTDIR")
    }

    /**
     * Runs `install.sh` for [version] from the release at [base], with `PATH` holding the stub `gh`, then the system
     * folders only, after [pathEntry] when there is one, so `~/.local/bin` is not on it by default. With [piped] the
     * script reaches `sh` on its standard input through a pipe, as `curl ... | sh` gives it. [shell] is the `SHELL` the
     * installer picks the profile from.
     */
    private fun install(
        version: String,
        base: Path = release,
        piped: Boolean = false,
        shell: String = "/bin/zsh",
        pathEntry: String? = null,
    ): LoopResult {
        val script = System.getProperty("loop.installScript") ?: fail("system property loop.installScript is not set")
        val command = if (piped) listOf("sh", "-c", "cat \"\$1\" | sh", "sh", script) else listOf("sh", script)
        val builder = ProcessBuilder(command).directory(root.toFile())
        isolate(builder.environment())
        builder.environment()["PATH"] = listOfNotNull(pathEntry, "$stubBin:/usr/bin:/bin").joinToString(":")
        builder.environment()["SHELL"] = shell
        builder.environment()["LOOP_VERSION"] = version
        builder.environment()["LOOP_RELEASE_BASE_URL"] = base.toUri().toString()
        return run(builder, "install.sh $version")
    }

    private fun run(
        builder: ProcessBuilder,
        label: String,
    ): LoopResult {
        val out = Files.createTempFile(root, "out", ".txt").toFile()
        val err = Files.createTempFile(root, "err", ".txt").toFile()
        val process = builder.redirectOutput(out).redirectError(err).start()
        if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            fail("$label did not exit in ${TIMEOUT_SECONDS}s")
        }
        return LoopResult(process.exitValue(), out.readText(), err.readText())
    }

    private fun linkOf(path: Path): String? = if (path.isSymbolicLink()) path.readSymbolicLink().toString() else null

    /** True when no temporary folder of the installer is left under `releases/`. */
    private fun noStagingLeft(): Boolean {
        val releases = loopHome.resolve("releases")
        return !releases.exists() || releases.listDirectoryEntries().none { it.fileName.toString().startsWith(".tmp-") }
    }

    /** Holds a run file of another project in this JVM, as a live `loop run` would, while [block] runs. */
    private fun <T> withLiveRun(block: () -> T): T {
        val record = RunRecord.ofCurrentProcess("run-live", fixture.workflow)
        val acquired = RunFiles(loopHome, ProjectId(OTHER_PROJECT)).acquire(record)
        val lock = (acquired as? RunFiles.Acquired.Held)?.lock ?: fail("could not hold the run file: $acquired")
        return try {
            block()
        } finally {
            lock.release()
        }
    }

    @Test
    fun `a first install through a pipe points current at the release, links loop and prints its version`() {
        stubGh()

        val result = install(OLD, piped = true)

        assertEquals(0, result.exitCode, result.toString())
        assertEquals("releases/$OLD", linkOf(current))
        assertEquals("$loopHome/current/bin/loop", linkOf(binLink))
        assertTrue(Files.isExecutable(loopHome.resolve("releases/$OLD/bin/loop")))
        assertContains(result.stdout, "Checked ${asset(OLD)} against SHA256SUMS.")
        assertContains(result.stdout, "Checked the build provenance attestation of ${asset(OLD)} with gh.")
        assertContains(ghLog.readText(), "attestation verify ")
        assertContains(ghLog.readText(), "--repo soulesidibe/Loop")
        assertEndsWithPathCommand(result, PATH_LINE)
        assertTrue(noStagingLeft(), "a temporary folder was left under releases/")
    }

    @Test
    fun `with the bin folder on the PATH it ends with the next step, names no PATH line and writes no profile`() {
        stubGh()

        for (pathEntry in listOf("${home.resolve(".local/bin")}", "${home.resolve(".local/bin")}/")) {
            val result = install(OLD, pathEntry = pathEntry)

            assertEquals(0, result.exitCode, result.toString())
            assertTrue(
                result.stdout.endsWith("\n\nloop $OLD\nNext, in a project folder: loop init\n"),
                result.toString(),
            )
            assertFalse(result.stdout.contains("PATH"), result.toString())
            assertFalse(result.stdout.contains("This terminal"), result.toString())
            assertFalse(profile.exists(), "the profile was written")
        }
    }

    @Test
    fun `under bash it adds the PATH line to the bash profile and ends with it`() {
        stubGh()

        val result = install(OLD, shell = "/bin/bash")

        val bashProfile = home.resolve(if (platform.startsWith("macos")) ".bash_profile" else ".bashrc")
        assertEndsWithPathCommand(result, PATH_LINE)
        assertContains(result.stdout, "to the PATH in $bashProfile, for each new terminal.\n")
        assertEquals(
            PATH_LINE,
            bashProfile
                .readText()
                .trimEnd()
                .lines()
                .last(),
        )
        assertFalse(profile.exists(), "the zsh profile was written")
    }

    @Test
    fun `under fish it ends with fish_add_path and writes no profile`() {
        stubGh()

        val result = install(OLD, shell = "/opt/homebrew/bin/fish")

        assertEndsWithPathCommand(result, "fish_add_path \"\$HOME/.local/bin\"")
        assertFalse(result.stdout.contains("export PATH"), result.toString())
        assertEquals(listOf(".local"), home.listDirectoryEntries().map { it.fileName.toString() }, "a profile was written")
    }

    @Test
    fun `the export line it prints makes a real sh find loop`() {
        stubGh()
        val line = pathCommandOf(install(OLD, shell = "/bin/sh"))

        val builder = ProcessBuilder("/bin/sh", "-c", "$line; command -v loop").directory(root.toFile())
        builder.environment().clear()
        builder.environment()["HOME"] = home.toString()
        builder.environment()["PATH"] = "/usr/bin:/bin"
        val shell = run(builder, "sh")

        assertEquals(0, shell.exitCode, shell.toString())
        assertEquals(binLink.toString(), shell.stdout.trim())
    }

    @Test
    fun `a run started through the current link hands its agents the versioned launcher`() {
        stubGh()
        assertEquals(0, install(OLD).exitCode)
        val recorded = root.resolve("launcher.txt")
        val agent = fixture.agentScript.readText()
        fixture.agentScript.writeText(agent.replaceFirst("set -e\n", "set -e\necho \"\$LOOP_LAUNCHER\" > '$recorded'\n"))
        fixture.issue("t-1")

        val builder =
            ProcessBuilder(
                binLink.toString(),
                "run",
                fixture.workflow.toString(),
                "--once",
            ).directory(fixture.projectDir.toFile())
        isolate(builder.environment())
        val result = run(builder, "loop run")

        assertEquals(0, result.exitCode, result.toString())
        val launcher = recorded.readText().trim()
        assertEquals(loopHome.toRealPath().resolve("releases/$OLD/bin/loop").toString(), launcher)
        assertFalse(launcher.contains("/current/"), launcher)
    }

    @Test
    fun `running it twice adds the PATH line once, after a newline the profile lacked`() {
        stubGh()
        profile.writeText("alias ll='ls -l'")

        val first = install(OLD)
        val second = install(OLD)

        assertEquals(0, first.exitCode, first.toString())
        assertEquals(0, second.exitCode, second.toString())
        assertEquals(
            listOf("alias ll='ls -l'", "# Added by the Loop installer", "export PATH=\"\$HOME/.local/bin:\$PATH\""),
            profile.readText().trimEnd().lines(),
        )
        assertContains(first.stdout, "Added ${home.resolve(".local/bin")} to the PATH in $profile, for each new terminal.\n")
        assertEndsWithPathCommand(first, PATH_LINE)
        assertContains(
            second.stdout,
            "$profile already adds ${home.resolve(".local/bin")} to the PATH of each new terminal.\n",
        )
        assertEndsWithPathCommand(second, PATH_LINE)
        assertContains(second.stdout, "loop $OLD was already in ${loopHome.resolve("releases/$OLD")}.")
    }

    @Test
    fun `under csh it writes no profile and names the cshrc, even when there is a tcshrc`() {
        stubGh()

        val bare = install(OLD, shell = "/bin/csh")
        val entries = home.listDirectoryEntries().map { it.fileName.toString() }
        home.resolve(".tcshrc").writeText("set prompt='> '\n")
        val withTcshrc = install(OLD, shell = "/bin/csh")

        assertEquals(listOf(".local"), entries, "a profile was written")
        for (result in listOf(bare, withTcshrc)) {
            assertCshAdvice(result, rc = home.resolve(".cshrc"))
        }
        assertEquals("set prompt='> '\n", home.resolve(".tcshrc").readText())
        assertFalse(home.resolve(".cshrc").exists(), "the cshrc was written")
    }

    @Test
    fun `under tcsh it names the tcshrc when there is one, else the cshrc, and writes neither`() {
        stubGh()

        val bare = install(OLD, shell = "/bin/tcsh")
        home.resolve(".tcshrc").writeText("set prompt='> '\n")
        val withTcshrc = install(OLD, shell = "/bin/tcsh")

        assertCshAdvice(bare, rc = home.resolve(".cshrc"))
        assertCshAdvice(withTcshrc, rc = home.resolve(".tcshrc"))
        assertEquals("set prompt='> '\n", home.resolve(".tcshrc").readText())
        assertFalse(home.resolve(".cshrc").exists(), "the cshrc was written")
        assertFalse(home.resolve(".profile").exists(), "the profile was written")
    }

    @Test
    fun `the setenv line it prints puts the bin folder first on the PATH of a real csh`() {
        val csh = Path("/bin/csh")
        assumeTrue(Files.isExecutable(csh), "no csh at $csh")
        stubGh()
        val result = install(OLD, shell = csh.toString())
        assertEquals(0, result.exitCode, result.toString())
        val line = pathCommandOf(result)

        val builder = ProcessBuilder(csh.toString(), "-f", "-c", "$line; echo \"\$PATH\"").directory(root.toFile())
        builder.environment().clear()
        builder.environment()["HOME"] = home.toString()
        builder.environment()["PATH"] = "/usr/bin:/bin"
        val shell = run(builder, "csh")

        assertEquals(0, shell.exitCode, shell.toString())
        assertEquals("${home.resolve(".local/bin")}:/usr/bin:/bin", shell.stdout.trim())
    }

    @Test
    fun `a SHELL that starts with a dash picks the profile of the shell it names`() {
        stubGh()

        val result = install(OLD, shell = "-zsh")

        assertEquals(0, result.exitCode, result.toString())
        assertContains(result.stdout, "Added ${home.resolve(".local/bin")} to the PATH in $profile, for each new terminal.\n")
        assertFalse(result.stderr.contains("basename"), result.toString())
        assertFalse(home.resolve(".profile").exists(), "the sh fallback profile was written")
    }

    /** The command [result] tells the user to run in this terminal: its one indented line. */
    private fun pathCommandOf(result: LoopResult): String {
        val lines = result.stdout.lines().filter { it.startsWith("    ") }
        return lines.singleOrNull()?.trim() ?: fail("not one command to run in: ${result.stdout}")
    }

    /** [result] exited 0 and its last lines are the version, [command] for this terminal, then the next step. */
    private fun assertEndsWithPathCommand(
        result: LoopResult,
        command: String,
        version: String = OLD,
    ) {
        assertEquals(0, result.exitCode, result.toString())
        assertEquals(
            listOf(
                "loop $version",
                "",
                "This terminal does not find loop $version yet. First, run this line here:",
                "",
                "    $command",
                "",
                "Then, in a project folder, run: loop init",
            ),
            result.stdout
                .trimEnd()
                .lines()
                .takeLast(7),
            result.toString(),
        )
        assertFalse(result.stdout.contains("Next, in a project folder"), result.toString())
    }

    /** [result] exited 0 and gave the csh advice, naming [rc], with no `export` line. */
    private fun assertCshAdvice(
        result: LoopResult,
        rc: Path,
    ) {
        assertEndsWithPathCommand(result, CSH_LINE)
        assertContains(
            result.stdout,
            "${home.resolve(".local/bin")} is not on your PATH. The command below puts it there for this terminal only.\n" +
                "For each new terminal, add the same command to $rc.\n",
        )
        assertFalse(result.stdout.contains("export PATH"), result.toString())
    }

    @Test
    fun `an upgrade with no live run repoints current and keeps the older release`() {
        stubGh()
        assertEquals(0, install(OLD).exitCode)

        val result = install(NEW)

        assertEquals(0, result.exitCode, result.toString())
        assertEquals("releases/$NEW", linkOf(current))
        assertTrue(Files.isExecutable(loopHome.resolve("releases/$OLD/bin/loop")), "the older release was removed")
        assertContains(result.stdout, "Pointed $current at releases/$NEW, it pointed at releases/$OLD.")
        assertEndsWithPathCommand(result, PATH_LINE, NEW)
    }

    @Test
    fun `a newer version while a run is live refuses, names loop stop and installs nothing`() {
        stubGh()
        assertEquals(0, install(OLD).exitCode)

        val result = withLiveRun { install(NEW) }

        assertEquals(1, result.exitCode, result.toString())
        assertContains(result.stderr, "loop status: a run is in progress for project $OTHER_PROJECT")
        assertContains(result.stderr, "Run loop stop ${fixture.workflow} first.")
        assertContains(result.stderr, "loop install: a run is live under $loopHome, so current was not switched.")
        assertEquals("releases/$OLD", linkOf(current))
        assertFalse(loopHome.resolve("releases/$NEW").exists(), "the refused release was installed")
        assertTrue(noStagingLeft(), "a temporary folder was left under releases/")
    }

    @Test
    fun `a tampered archive fails the checksum and installs nothing`() {
        stubGh()
        val tampered = root.resolve("tampered")
        val dir = tampered.resolve(OLD).createDirectories()
        val original = release.resolve(OLD).resolve(asset(OLD)).readBytes()
        dir.resolve(asset(OLD)).writeBytes(original.copyOf(original.size - 1))
        Files.copy(release.resolve(OLD).resolve(SUMS), dir.resolve(SUMS))

        val result = install(OLD, base = tampered)

        assertEquals(1, result.exitCode, result.toString())
        assertContains(result.stderr, "loop install: ${asset(OLD)} does not match SHA256SUMS")
        assertContains(result.stderr, "Nothing was installed.")
        assertFalse(loopHome.resolve("releases").exists(), "releases/ was written")
        assertFalse(Files.exists(current, LinkOption.NOFOLLOW_LINKS), "current was written")
        assertFalse(Files.exists(binLink, LinkOption.NOFOLLOW_LINKS), "~/.local/bin/loop was written")
        assertFalse(profile.exists(), "the profile was written")
        assertFalse(ghLog.exists(), "gh ran on a tampered archive")
    }

    @Test
    fun `an archive with a path outside its top folder installs nothing`() {
        stubGh()
        listOf("traversal" to "loop-$OLD/../evil", "elsewhere" to "other/evil").forEach { (name, entry) ->
            val base = root.resolve(name)
            val dir = base.resolve(OLD).createDirectories()
            val archive = dir.resolve(asset(OLD))
            tarGz(archive, mapOf("loop-$OLD/bin/loop" to "evil\n", entry to "evil\n"))
            writeSums(dir, asset(OLD))

            val result = install(OLD, base = base)

            assertEquals(1, result.exitCode, "$entry\n$result")
            assertContains(result.stderr, "loop install: ${asset(OLD)} holds a path outside loop-$OLD/. Nothing was installed.")
            assertFalse(loopHome.resolve("releases").exists(), "releases/ was written for $entry")
            assertFalse(root.resolve("evil").exists(), "the entry $entry was unpacked")
        }
    }

    @Test
    fun `a failing attestation installs nothing`() {
        stubGh(verify = 1)

        val result = install(OLD)

        assertEquals(1, result.exitCode, result.toString())
        assertContains(result.stderr, "loop install: ${asset(OLD)} failed gh attestation verify --repo soulesidibe/Loop.")
        assertFalse(loopHome.resolve("releases").exists(), "releases/ was written")
    }

    @Test
    fun `a gh that is not signed in prints a note and the install goes on`() {
        stubGh(auth = 1)

        val result = install(OLD)

        assertEquals(0, result.exitCode, result.toString())
        assertContains(result.stdout, "gh is not signed in, so the build provenance attestation was not checked.")
        assertFalse(ghLog.readText().contains("attestation verify"), ghLog.readText())
        assertEquals("releases/$OLD", linkOf(current))
    }

    @Test
    fun `a regular file at the bin link refuses before anything is written`() {
        stubGh()
        assertEquals(0, install(OLD).exitCode)
        Files.delete(binLink)
        binLink.writeText("#!/bin/sh\n")

        val result = install(NEW)

        assertEquals(1, result.exitCode, result.toString())
        assertContains(result.stderr, "loop install: $binLink exists and is not a symlink. Move it away")
        assertEquals("releases/$OLD", linkOf(current))
        assertFalse(loopHome.resolve("releases/$NEW").exists(), "the refused release was installed")
    }

    /**
     * A release of [version] from before `loop status --live-runs` at `root/<version>-release`: its `bin/loop` prints its
     * version and a `status` usage without the flag.
     */
    private fun releaseWithoutCheck(version: String): Path {
        val base = root.resolve("$version-release")
        val dir = base.resolve(version).createDirectories()
        val launcher =
            """
            |#!/bin/sh
            |case "${'$'}1" in
            |    --version) echo "loop $version" ;;
            |    status) echo "Usage: loop status [<options>] [<path-to-workflow.md>]" ;;
            |esac
            |
            """.trimMargin()
        tarGz(dir.resolve(asset(version)), mapOf("loop-$version/bin/loop" to launcher))
        writeSums(dir, asset(version))
        return base
    }

    @Test
    fun `a release without the live run check is checked with the current launcher, and refused when none has it`() {
        stubGh()
        val older = releaseWithoutCheck(OLDER)

        // No current yet: nothing to switch away from, so the install goes on with a note.
        val fresh = install(OLDER, base = older)
        assertEquals(0, fresh.exitCode, fresh.toString())
        assertContains(fresh.stdout, "loop $OLDER cannot check for a live run and there is no current release yet, so the install goes on.")
        assertEquals("releases/$OLDER", linkOf(current))

        assertEquals(0, install(OLD).exitCode)

        // Back to the older release: the check runs with the launcher of current, which has the flag.
        val refused = withLiveRun { install(OLDER, base = older) }
        assertEquals(1, refused.exitCode, refused.toString())
        assertContains(refused.stderr, "loop status: a run is in progress for project $OTHER_PROJECT")
        assertContains(refused.stderr, "loop install: a run is live under $loopHome, so current was not switched.")
        assertEquals("releases/$OLD", linkOf(current))

        val back = install(OLDER, base = older)
        assertEndsWithPathCommand(back, PATH_LINE, OLDER)
        assertEquals("releases/$OLDER", linkOf(current))

        // Neither the new launcher nor the one of current has the flag: refused, current unchanged.
        val neither = install(OLDEST, base = releaseWithoutCheck(OLDEST))
        assertEquals(1, neither.exitCode, neither.toString())
        assertContains(
            neither.stderr,
            "loop install: cannot check for a live run: neither ${loopHome.resolve("releases")}/.tmp-$OLDEST-",
        )
        assertContains(neither.stderr, "nor $current/bin/loop has loop status --live-runs. Nothing was installed.")
        assertEquals("releases/$OLDER", linkOf(current))
        assertFalse(loopHome.resolve("releases/$OLDEST").exists(), "the refused release was installed")
        assertTrue(noStagingLeft(), "a temporary folder was left under releases/")
    }

    @Test
    fun `an unsupported platform is refused, naming it, before anything is written`() {
        stubGh()
        val uname = stubBin.resolve("uname")
        uname.writeText("#!/bin/sh\ncase \"${'$'}1\" in\n    -m) echo amd64 ;;\n    *) echo FreeBSD ;;\nesac\n")
        Files.setPosixFilePermissions(uname, PosixFilePermissions.fromString("rwxr-xr-x"))

        val result = install(OLD)

        assertEquals(1, result.exitCode, result.toString())
        assertEquals(
            "loop install: this platform is not supported: FreeBSD amd64. Loop installs on macOS and Linux, arm64 or x64.",
            result.stderr.trim(),
        )
        assertFalse(loopHome.resolve("releases").exists(), "releases/ was written")
        assertFalse(Files.exists(binLink, LinkOption.NOFOLLOW_LINKS), "~/.local/bin/loop was written")
    }

    companion object {
        private const val OLD = "0.0.1"
        private const val NEW = "0.0.2"

        /** Releases from before `loop status --live-runs`, made by [releaseWithoutCheck]. */
        private const val OLDER = "0.0.0"
        private const val OLDEST = "0.0.0-rc.1"
        private const val SUMS = "SHA256SUMS"
        private const val OTHER_PROJECT = "0123456789abcdef"
        private const val TIMEOUT_SECONDS = 180L
        private const val PATH_LINE = "export PATH=\"\$HOME/.local/bin:\$PATH\""
        private const val CSH_LINE = "setenv PATH \"\$HOME/.local/bin:\$PATH\""

        /** This machine's platform, as `install.sh` names it. */
        private val platform: String by lazy {
            val os = if (System.getProperty("os.name").startsWith("Mac")) "macos" else "linux"
            val arch =
                when (val name = System.getProperty("os.arch")) {
                    "aarch64", "arm64" -> "arm64"
                    "x86_64", "amd64" -> "x64"
                    else -> fail("no platform archive for $name")
                }
            "$os-$arch"
        }

        private fun asset(version: String): String = "loop-$version-$platform.tar.gz"

        private val shared = lazy { Files.createTempDirectory("loop-install-script") }

        private val releaseFolder =
            lazy {
                val base = shared.value.resolve("release")
                val appHome = Path(System.getProperty("loop.launcher")).parent.parent
                listOf(OLD, NEW).forEach { version ->
                    val stage = shared.value.resolve("stage-$version").createDirectories()
                    val top = stage.resolve("loop-$version")
                    exec(listOf("cp", "-R", appHome.toString(), top.toString()))
                    val info = top.resolve("build-info.properties")
                    info.writeText(info.readText().lines().joinToString("\n") { if (it.startsWith("version=")) "version=$version" else it })
                    val dir = base.resolve(version).createDirectories()
                    exec(listOf("tar", "-czf", dir.resolve(asset(version)).toString(), "-C", stage.toString(), "loop-$version"))
                    writeSums(dir, asset(version))
                }
                base
            }

        /** The fake release, `<version>/<asset>` and `<version>/SHA256SUMS` for [OLD] and [NEW], built once. */
        private val release: Path by releaseFolder

        @OptIn(ExperimentalPathApi::class)
        @AfterAll
        @JvmStatic
        fun removeRelease() {
            if (shared.isInitialized()) shared.value.deleteRecursively()
        }

        private fun exec(command: List<String>) {
            val builder = ProcessBuilder(command).redirectErrorStream(true)
            // bsdtar would add AppleDouble files of extended attributes.
            builder.environment()["COPYFILE_DISABLE"] = "1"
            val process = builder.start()
            val output = process.inputStream.bufferedReader().readText()
            check(process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS) && process.exitValue() == 0) { "$command failed: $output" }
        }

        /**
         * `SHA256SUMS` in [dir] for [asset], after a line for the platform independent archive of the same version, so a
         * match on part of a name would pick the wrong digest.
         */
        private fun writeSums(
            dir: Path,
            asset: String,
        ) {
            val digest = MessageDigest.getInstance("SHA-256").digest(dir.resolve(asset).readBytes()).joinToString("") { "%02x".format(it) }
            val version = asset.removePrefix("loop-").substringBefore("-$platform")
            dir.resolve(SUMS).writeText("${"0".repeat(64)}  loop-$version.tar.gz\n$digest  $asset\n")
        }

        /**
         * A gzipped ustar archive of [files], each name an executable regular file holding its text, written byte by
         * byte so any name fits.
         */
        private fun tarGz(
            target: Path,
            files: Map<String, String>,
        ) {
            GZIPOutputStream(Files.newOutputStream(target)).use { out ->
                files.forEach { (name, text) ->
                    val data = text.toByteArray()
                    val header = ByteArray(BLOCK)

                    fun put(
                        offset: Int,
                        text: String,
                    ) = text.toByteArray(Charsets.US_ASCII).copyInto(header, offset)
                    put(0, name)
                    put(100, "0000755\u0000")
                    put(108, "0000000\u0000")
                    put(116, "0000000\u0000")
                    put(124, "%011o\u0000".format(data.size))
                    put(136, "%011o\u0000".format(0))
                    put(148, " ".repeat(8))
                    put(156, "0")
                    put(257, "ustar\u0000")
                    put(263, "00")
                    put(148, "%06o\u0000 ".format(header.sumOf { it.toInt() and 0xff }))
                    out.write(header)
                    out.write(data)
                    out.write(ByteArray((BLOCK - data.size % BLOCK) % BLOCK))
                }
                out.write(ByteArray(2 * BLOCK))
            }
        }

        private const val BLOCK = 512
    }
}
