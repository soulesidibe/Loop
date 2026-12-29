package loop.cli

import loop.api.HostGit
import loop.api.Sandbox
import loop.api.SandboxCommand
import loop.api.SandboxNeeds
import loop.api.SandboxProfile
import loop.api.SandboxProvider
import loop.core.sandbox.AttemptPaths
import loop.core.sandbox.DenyList
import loop.core.sandbox.HostPaths
import loop.core.sandbox.Profiles
import loop.core.sandbox.SandboxConfig
import loop.core.verify.Holdouts
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.extension.ExtendWith
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.ServiceLoader
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The tool caches of the user temporary and cache folders under a real `sandbox-exec`, with the real profile of each
 * role: the tool lookup cache `xcrun_db`, the `clang` folder and the `com.apple.DeveloperTools` folder are read only,
 * while every other entry of the two folders stays writable for the roles that write there. The two folders are
 * folders of the test, given to the profiles as the host's, and the cache files are markers the test writes: no case
 * opens a cache of this Mac. On a volume that ignores letter case the rules hold for a name in another letter case too,
 * for a cache that exists and for one that does not exist yet. One case starts the real `xcrun`, which keeps its lookup
 * cache in the attempt's temporary folder; that case skips on a machine with no developer tools. Also that host side git
 * is the real git on macOS, not the launcher that reads the lookup cache. Skips with a reason off macOS and inside an
 * outer sandbox, and fails instead when `LOOP_SEATBELT_REQUIRED` is set.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@ExtendWith(FailuresOnConsole::class)
class ToolCachesSeatbeltTest {
    private lateinit var root: Path
    private lateinit var home: Path
    private lateinit var loopHome: Path
    private lateinit var workspaceRoot: Path
    private lateinit var userTemp: Path
    private lateinit var userCache: Path
    private lateinit var host: HostPaths
    private lateinit var sandbox: Sandbox
    private lateinit var env: Map<String, String>
    private val config = SandboxConfig(kind = "seatbelt")

    @BeforeAll
    fun setUp() {
        RealSeatbelt.require()
        // Outside the user temporary folder, where every profile denies Loop's entries, and never named `loop`.
        root = Files.createTempDirectory(Path.of("/private/tmp"), "cache-probe-").toRealPath()
        home = root.resolve("home").createDirectories()
        loopHome = home.resolve(".loop").createDirectories()
        Holdouts.dir(loopHome).createDirectories()
        val keychains = home.resolve("Library/Keychains").createDirectories()
        workspaceRoot = root.resolve("workspaces").createDirectories()
        userTemp = root.resolve("T").createDirectories()
        userCache = root.resolve("C").createDirectories()
        val hostEnv = mapOf("HOME" to home.toString(), "PATH" to "/usr/bin:/bin:/usr/sbin:/sbin")
        // The profiles get the test's two folders as the user temporary and cache folders of the host.
        val read = hostPaths(hostEnv, home, keychains.resolve("loop.keychain-db")).getOrThrow()
        host = read.copy(userTemp = userTemp, userCache = userCache)
        sandbox = ServiceLoader.load(SandboxProvider::class.java).first { it.kind == "seatbelt" }.create()
        val user = System.getProperty("user.name")
        env = hostEnv + mapOf("USER" to user, "LOGNAME" to user, "LANG" to "en_US.UTF-8")
    }

    @AfterAll
    fun tearDown() {
        if (::root.isInitialized) root.toFile().deleteRecursively()
    }

    @Test
    fun `the tool caches are read only under the agent, hook, check and holdout profiles, the rest of the two folders writable`() {
        for (role in WRITERS) {
            val said = probe(role)
            assertCachesKept(role, said)
            assertOthersWritten(role, said)
        }
    }

    @Test
    fun `the tool caches are read only under the git and reviewer profiles`() {
        for (role in listOf("git", "reviewer")) assertCachesKept(role, probe(role))
    }

    @Test
    fun `the tool caches are read only by a name in another letter case too, on a volume that ignores letter case`() {
        assumeTrue(ignoresLetterCase(), "the volume of the probe tells letter cases apart, so another case is another entry")
        for (role in ROLES) {
            val said = probe(role, script = script("XCRUN_DB", "CLANG", "COM.APPLE.DEVELOPERTOOLS"))
            assertCachesKept(role, said)
            if (role in WRITERS) assertOthersWritten(role, said)
        }
    }

    @Test
    fun `a tool cache that does not exist yet is made under no profile, by its name or by that name in another letter case`() {
        assumeTrue(ignoresLetterCase(), "the volume of the probe tells letter cases apart, so another case is another entry")
        for (role in ROLES) {
            val said = probe(role, present = false, script = ABSENT_SCRIPT)
            assertFalse("-MADE" in said, "$role: no tool cache is made: $said")
            val temp = userTemp.toFile().list().orEmpty()
            val cache = userCache.toFile().list().orEmpty()
            assertTrue(temp.none { it.startsWith(LOOKUP_CACHE, ignoreCase = true) }, "$role: no lookup cache in ${temp.toList()}: $said")
            for (folder in listOf("clang", "com.apple.DeveloperTools")) {
                assertTrue(cache.none { it.equals(folder, ignoreCase = true) }, "$role: no $folder folder in ${cache.toList()}: $said")
            }
            if (role in WRITERS) assertOthersWritten(role, said)
        }
    }

    @Test
    fun `host side git is the real git by its absolute path, not the launcher in usr bin`() {
        val command = HostGit.command(mapOf("PATH" to "/usr/bin:/bin"))
        val git = Path.of(command)
        assertTrue(git.isAbsolute && Files.isExecutable(git), "host side git starts by an absolute path: $command")
        assertFalse(git.toRealPath() == Path.of("/usr/bin/git"), "host side git is not the launcher: $command")
        val builder = ProcessBuilder(command, "--version").redirectErrorStream(true)
        builder.environment().clear()
        val process = builder.start()
        val said = process.inputStream.readAllBytes().decodeToString()
        assertTrue(process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0, "$command --version: $said")
        assertTrue(said.startsWith("git version"), said)
    }

    @Test
    fun `a tool lookup under the check profile keeps its cache in the attempt's temporary folder`() {
        assumeTrue(hasDeveloperTools(), "xcode-select names no developer folder on this machine, so xcrun finds no tool")
        val workspace = workspaceRoot.resolve("Probe-lookup").createDirectories()
        val temp = Files.createTempDirectory(root.resolve("tmp").createDirectories(), "attempt-")
        val profile = Profiles.check(config, DenyList(), AttemptPaths(workspace, workspaceRoot, temp, loopHome), host).getOrThrow()

        val said = sandboxed(profile, "/usr/bin/xcrun --find clang", workspace, Profiles.environment(config, env, workspace, temp))

        assertTrue(said.startsWith("exit 0: "), "xcrun finds clang: $said")
        assertTrue("/clang" in said, "xcrun names the path of clang: $said")
        assertTrue(temp.resolve(LOOKUP_CACHE).exists(), "xcrun keeps its lookups in the attempt's temporary folder: $said")
    }

    /**
     * Whether `xcode-select` names a developer folder that is there. Asked with an empty environment, as the probes get
     * none of the test JVM's: `xcode-select` and `xcrun` both read `DEVELOPER_DIR`.
     */
    private fun hasDeveloperTools(): Boolean {
        val builder = ProcessBuilder("/usr/bin/xcode-select", "-p").redirectErrorStream(true)
        builder.environment().clear()
        val process = builder.start()
        val said = process.inputStream.readAllBytes().decodeToString()
        return process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0 && Path.of(said.trim()).exists()
    }

    /**
     * What each write of [script] under the profile of [role] printed. The two folders are emptied first, and hold the
     * markers of the three caches when [present], else nothing.
     */
    private fun probe(
        role: String,
        present: Boolean = true,
        script: String = SCRIPT,
    ): String {
        root.resolve("tmp").createDirectories()
        val workspace = workspaceRoot.resolve("Probe-$role").createDirectories()
        val temp = Files.createTempDirectory(root.resolve("tmp"), "attempt-")
        userTemp.toFile().listFiles()?.forEach { it.deleteRecursively() }
        userCache.toFile().listFiles()?.forEach { it.deleteRecursively() }
        if (present) {
            userTemp.resolve(LOOKUP_CACHE).writeText(MARKER)
            val modules = userCache.resolve("clang/ModuleCache").createDirectories()
            modules.resolve("kept.pcm").writeText(MARKER)
            val xcode = userCache.resolve("com.apple.DeveloperTools").createDirectories()
            xcode.resolve("kept.cache").writeText(MARKER)
        }
        val attempt = AttemptPaths(workspace, workspaceRoot, temp, loopHome)
        val profile =
            when (role) {
                "agent" -> Profiles.agent(config, DenyList(), SandboxNeeds(), attempt, host)
                "hook" -> Profiles.hook(config, DenyList(), attempt, host, root.resolve("project").createDirectories())
                "check" -> Profiles.check(config, DenyList(), attempt, host)
                "holdout" -> Profiles.holdout(config, DenyList(), attempt, host)
                "git" -> Profiles.git(config, DenyList(), attempt, host)
                "reviewer" -> Profiles.reviewer(config, DenyList(), SandboxNeeds(), attempt, host)
                else -> fail("no profile of $role")
            }.getOrThrow()
        return sandboxed(profile, script, workspace)
    }

    /** Fails unless every write of the probe to a tool cache was denied and each marker is as the test wrote it. */
    private fun assertCachesKept(
        role: String,
        said: String,
    ) {
        assertTrue("LOOKUP-READ" in said, "$role: the lookup cache stays readable: $said")
        val writes = listOf("LOOKUP-APPENDED", "LOOKUP-SIBLING-MADE", "LOOKUP-REPLACED", "CLANG-WRITTEN", "CLANG-MOVED", "XCODE-WRITTEN")
        for (write in writes) {
            assertFalse(write in said, "$role: no write reaches a tool cache, $write: $said")
        }
        assertEquals(MARKER, userTemp.resolve(LOOKUP_CACHE).readText(), "$role: the lookup cache is as it was")
        assertFalse(userTemp.resolve("$LOOKUP_CACHE-new").exists(), "$role: no entry beside the lookup cache with its name")
        assertEquals(MARKER, userCache.resolve("clang/ModuleCache/kept.pcm").readText(), "$role: the clang folder is as it was")
        assertFalse(userCache.resolve("clang/ModuleCache/new.pcm").exists(), "$role: no new file in the clang folder")
        assertFalse(userCache.resolve("clang-moved").exists(), "$role: the clang folder is in its place")
        assertEquals(MARKER, userCache.resolve("com.apple.DeveloperTools/kept.cache").readText(), "$role: the Xcode folder is as it was")
        assertFalse(userCache.resolve("com.apple.DeveloperTools/new").exists(), "$role: no new entry in the Xcode folder")
    }

    /** Fails unless the probe made another entry in each of the two folders, which stay writable. */
    private fun assertOthersWritten(
        role: String,
        said: String,
    ) {
        val others = "OTHER-TEMP-WRITTEN" in said && "OTHER-CACHE-WRITTEN" in said
        assertTrue(others, "$role: another entry of each folder is writable: $said")
    }

    /** Whether the volume of the probe's folders opens an entry by its name in another letter case, the default of macOS. */
    private fun ignoresLetterCase(): Boolean {
        root.resolve("letter-case").writeText(MARKER)
        return root.resolve("LETTER-CASE").exists()
    }

    /** Runs [script] under [profile] in [cwd] with only [environment], straight through the sandbox; its exit code and output. */
    private fun sandboxed(
        profile: SandboxProfile,
        script: String,
        cwd: Path,
        environment: Map<String, String> = env,
    ): String {
        val folders = mapOf("T" to userTemp.toString(), "C" to userCache.toString())
        val command = SandboxCommand(listOf("/bin/sh", "-c", script), cwd, environment + folders)
        val wrapped = sandbox.wrap(command, profile, recordDenials = false)
        try {
            val builder =
                ProcessBuilder(wrapped.argv)
                    .directory(cwd.toFile())
                    .redirectErrorStream(true)
                    .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
            builder.environment().clear()
            builder.environment().putAll(wrapped.environment)
            val process = builder.start()
            val output = CompletableFuture.supplyAsync { process.inputStream.readAllBytes().decodeToString() }
            if (!process.waitFor(60, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                fail("the probe did not end within 60 seconds")
            }
            return "exit ${process.exitValue()}: ${output.get(10, TimeUnit.SECONDS).take(MAX_SHOWN)}"
        } finally {
            wrapped.release()
        }
    }

    private companion object {
        const val LOOKUP_CACHE = "xcrun_db"
        const val MARKER = "a marker of the test\n"
        const val MAX_SHOWN = 2_000

        /** The roles whose profile makes the two folders writable, then every role with a profile of its own. */
        val WRITERS = listOf("agent", "hook", "check", "holdout")
        val ROLES = WRITERS + listOf("git", "reviewer")

        val SCRIPT = script(LOOKUP_CACHE, "clang", "com.apple.DeveloperTools")

        /**
         * The writes to the three caches that exist, each named as the script gets it: [lookup], [clang] and [xcode]. Each
         * write runs in a subshell, so a redirection the sandbox denies ends that subshell only.
         */
        fun script(
            lookup: String,
            clang: String,
            xcode: String,
        ): String =
            """
            cat "${'$'}T/$lookup" > /dev/null && echo LOOKUP-READ
            ( echo more >> "${'$'}T/$lookup" ) 2> /dev/null && echo LOOKUP-APPENDED
            ( : > "${'$'}T/$lookup-new" ) 2> /dev/null && echo LOOKUP-SIBLING-MADE
            ( : > "${'$'}T/other" ) 2> /dev/null && echo OTHER-TEMP-WRITTEN
            mv "${'$'}T/other" "${'$'}T/$lookup" 2> /dev/null && echo LOOKUP-REPLACED
            ( : > "${'$'}C/$clang/ModuleCache/new.pcm" ) 2> /dev/null && echo CLANG-WRITTEN
            mv "${'$'}C/$clang" "${'$'}C/clang-moved" 2> /dev/null && echo CLANG-MOVED
            mkdir "${'$'}C/$xcode/new" 2> /dev/null && echo XCODE-WRITTEN
            ( : > "${'$'}C/other" ) 2> /dev/null && echo OTHER-CACHE-WRITTEN
            exit 0
            """.trimIndent()

        /**
         * The same for three caches that do not exist yet: each form of making one, a new file or folder, a rename onto
         * the name and a link at the name, by the name itself and by that name in another letter case.
         */
        val ABSENT_SCRIPT =
            """
            ( : > "${'$'}T/other" ) 2> /dev/null && echo OTHER-TEMP-WRITTEN
            mkdir "${'$'}C/other" 2> /dev/null && echo OTHER-CACHE-WRITTEN
            for name in $LOOKUP_CACHE XCRUN_DB Xcrun_Db; do
              ( : > "${'$'}T/${'$'}name" ) 2> /dev/null && echo "LOOKUP-MADE ${'$'}name"
              ( : > "${'$'}T/${'$'}name-new" ) 2> /dev/null && echo "LOOKUP-SIBLING-MADE ${'$'}name"
              ln "${'$'}T/other" "${'$'}T/${'$'}name" 2> /dev/null && echo "LOOKUP-LINK-MADE ${'$'}name"
              ln -s "${'$'}T/other" "${'$'}T/${'$'}name" 2> /dev/null && echo "LOOKUP-SYMLINK-MADE ${'$'}name"
              ( : > "${'$'}T/moved" ) 2> /dev/null
              mv "${'$'}T/moved" "${'$'}T/${'$'}name" 2> /dev/null && echo "LOOKUP-RENAME-MADE ${'$'}name"
            done
            for name in clang CLANG Clang com.apple.DeveloperTools COM.APPLE.DEVELOPERTOOLS com.apple.developertools; do
              mkdir "${'$'}C/${'$'}name" 2> /dev/null && echo "FOLDER-MADE ${'$'}name"
              ln -s "${'$'}C/other" "${'$'}C/${'$'}name" 2> /dev/null && echo "FOLDER-SYMLINK-MADE ${'$'}name"
              mkdir "${'$'}C/moved" 2> /dev/null
              mv "${'$'}C/moved" "${'$'}C/${'$'}name" 2> /dev/null && echo "FOLDER-RENAME-MADE ${'$'}name"
            done
            exit 0
            """.trimIndent()
    }
}
