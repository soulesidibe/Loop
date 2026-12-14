package loop.cli

import loop.api.ProjectId
import org.junit.jupiter.api.AfterAll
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

    /** The env of every process here: no inherited `LOOP_*`, the fixture's `HOME` and `LOOP_HOME`, the test's Java. */
    private fun isolate(env: MutableMap<String, String>) {
        env.keys.removeIf { it.startsWith("LOOP_") || it.startsWith("GIT_") || it == "JAVA_OPTS" || it == "ZDOTDIR" }
        env["GIT_CONFIG_NOSYSTEM"] = "1"
        env["HOME"] = home.toString()
        env["LOOP_HOME"] = loopHome.toString()
        env["JAVA_HOME"] = System.getProperty("java.home")
        env["TMPDIR"] = System.getProperty("java.io.tmpdir")
        val sqliteTmp = root.resolve("sqlite-tmp").createDirectories()
        env["LOOP_OPTS"] = "\"-Dorg.sqlite.tmpdir=$sqliteTmp\" -XX:TieredStopAtLevel=1 -XX:+UseSerialGC -Xmx256m"
    }

    /**
     * Runs `install.sh` for [version] from the release at [base], with `PATH` holding the stub `gh`, then the system
     * folders only, so `~/.local/bin` is not on it. With [piped] the script reaches `sh` on its standard input through a
     * pipe, as `curl ... | sh` gives it.
     */
    private fun install(
        version: String,
        base: Path = release,
        piped: Boolean = false,
    ): LoopResult {
        val script = System.getProperty("loop.installScript") ?: fail("system property loop.installScript is not set")
        val command = if (piped) listOf("sh", "-c", "cat \"\$1\" | sh", "sh", script) else listOf("sh", script)
        val builder = ProcessBuilder(command).directory(root.toFile())
        isolate(builder.environment())
        builder.environment()["PATH"] = "$stubBin:/usr/bin:/bin"
        builder.environment()["SHELL"] = "/bin/zsh"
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
        val lines = result.stdout.trimEnd().lines()
        assertEquals(listOf("loop $OLD", "Next, in a project folder: loop init"), lines.takeLast(2), result.toString())
        assertTrue(noStagingLeft(), "a temporary folder was left under releases/")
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
        assertContains(first.stdout, "Added ${home.resolve(".local/bin")} to the PATH in $profile.")
        assertContains(second.stdout, "$profile already adds ${home.resolve(".local/bin")} to the PATH.")
        assertContains(second.stdout, "loop $OLD was already in ${loopHome.resolve("releases/$OLD")}.")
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
        assertEquals(
            "loop $NEW",
            result.stdout
                .trimEnd()
                .lines()
                .takeLast(2)
                .first(),
        )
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
            tarGz(archive, listOf("loop-$OLD/bin/loop", entry))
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

    companion object {
        private const val OLD = "0.0.1"
        private const val NEW = "0.0.2"
        private const val SUMS = "SHA256SUMS"
        private const val OTHER_PROJECT = "0123456789abcdef"
        private const val TIMEOUT_SECONDS = 180L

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

        /** A gzipped ustar archive of [names], each a small regular file, written byte by byte so any name fits. */
        private fun tarGz(
            target: Path,
            names: List<String>,
        ) {
            GZIPOutputStream(Files.newOutputStream(target)).use { out ->
                names.forEach { name ->
                    val data = "evil\n".toByteArray()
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
                    out.write(ByteArray(BLOCK - data.size))
                }
                out.write(ByteArray(2 * BLOCK))
            }
        }

        private const val BLOCK = 512
    }
}
