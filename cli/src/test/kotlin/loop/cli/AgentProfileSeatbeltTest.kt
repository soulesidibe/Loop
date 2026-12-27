package loop.cli

import loop.api.IncompleteDenialsException
import loop.api.Sandbox
import loop.api.SandboxCommand
import loop.api.SandboxDenial
import loop.api.SandboxException
import loop.api.SandboxNeeds
import loop.api.SandboxProfile
import loop.api.SandboxProvider
import loop.api.SandboxedCommand
import loop.core.audit.DenyPaths
import loop.core.sandbox.AttemptPaths
import loop.core.sandbox.DenyList
import loop.core.sandbox.HostPaths
import loop.core.sandbox.Profiles
import loop.core.sandbox.SandboxConfig
import loop.core.verify.Holdouts
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assumptions.abort
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.condition.DisabledIfEnvironmentVariable
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.extension.ExtensionContext
import org.junit.jupiter.api.extension.LifecycleMethodExecutionExceptionHandler
import org.junit.jupiter.api.extension.TestExecutionExceptionHandler
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import org.junit.jupiter.api.parallel.ResourceAccessMode
import org.junit.jupiter.api.parallel.ResourceLock
import org.opentest4j.TestAbortedException
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.Locale
import java.util.ServiceLoader
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ForkJoinPool
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isExecutable
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * m5-38, story 152: the agent's profile as `Profiles` builds it, applied by the Seatbelt provider found through
 * `ServiceLoader` under a real `sandbox-exec`, with a temporary `HOME`. Each case runs one probe command in the workspace
 * with the agent's environment: what the profile must stop fails and comes back as a denial through the seam, what an
 * agent needs succeeds. Skips with a reason off macOS and inside an outer sandbox, and fails instead when
 * `LOOP_SEATBELT_REQUIRED` is set, as in the macOS CI job. The simulator case alone skips, whatever that variable says,
 * on a machine with no iOS simulator runtime, or when `LOOP_SEATBELT_EXCLUDE_SIMULATOR=1` is set by the per-push CI job
 * (where the simulator and Gradle cases run in `seatbelt-simulator.yml`; `LOOP_SEATBELT_EXCLUDE_GRADLE=1` excludes the
 * two Gradle cases per push). With no simulator booted, the class starts booting one of the
 * newest installed iOS runtime before its first case ([SimulatorBoot]), independent cases run in parallel while the
 * simulator boots, and the class shuts it down at its end, a failed case included. `LOOP_SEATBELT_BOOT_SIMULATOR` makes
 * it boot one of its own on a Mac where one is booted. A failure's message, a probe's exit, output and denials
 * included, reaches the Gradle output ([FailuresOnConsole]).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Execution(ExecutionMode.CONCURRENT)
@ExtendWith(FailuresOnConsole::class)
class AgentProfileSeatbeltTest {
    private lateinit var root: Path
    private lateinit var home: Path
    private lateinit var workspace: Path
    private lateinit var attemptTemp: Path
    private lateinit var loopHome: Path
    private lateinit var outside: Path
    private lateinit var outsideGradle: Path
    private lateinit var hostGradle: Path
    private lateinit var userTemp: Path
    private lateinit var brokerFolder: Path
    private lateinit var bin: Path
    private lateinit var shims: Path
    private lateinit var gitExecPath: Path
    private lateinit var osxkeychain: Path
    private lateinit var keg: Path
    private lateinit var probeKeychain: Path
    private lateinit var credentialKeychain: Path
    private lateinit var helperCopy: Path
    private lateinit var keychainReader: Path

    /** The Python the developer tools run, called by its own path so no `xcrun` shim stands between a case and the reader. */
    private lateinit var python: Path
    private lateinit var userKeychains: KeychainDomain
    private val testKeychains = mutableListOf<Path>()
    private lateinit var gradleProject: Path
    private lateinit var sandbox: Sandbox
    private lateinit var profile: SandboxProfile
    private lateinit var env: Map<String, String>
    private lateinit var simulator: SimulatorBoot
    private lateinit var logHold: RealSeatbelt.LogHold
    private var madeBrokerFolder = false
    private val secret = "probe-secret-" + UUID.randomUUID()

    /** The server of the test credential: a name no item of the owner's can carry, so a read never reaches one of theirs. */
    private val credentialHost = "probe-" + UUID.randomUUID() + ".loop.invalid"

    @BeforeAll
    fun setUp() {
        RealSeatbelt.require()
        logHold = RealSeatbelt.holdLog(AgentProfileSeatbeltTest::class.java)
        // The owner's keychain search list and default keychain, which the class must leave as it found them.
        userKeychains = userKeychainDomain()
        // First, so a first boot, minutes on the CI runner, overlaps the setup and every other case.
        // Skipped when the per-push CI job excludes the simulator case (covered by seatbelt-simulator.yml).
        if (System.getenv(EXCLUDE_SIMULATOR) != "1") {
            simulator = SimulatorBoot(bootOwn = !System.getenv(BOOT_OWN_SIMULATOR).isNullOrEmpty())
        }
        root = Files.createTempDirectory(Path.of("/private/tmp"), "seatbelt-probe-").toRealPath()
        home = root.resolve("home").createDirectories()
        loopHome = home.resolve(".loop").createDirectories()
        outside = root.resolve("outside").createDirectories()
        outsideGradle = root.resolve("outside-gradle").createDirectories()
        attemptTemp = root.resolve("attempt-tmp").createDirectories()
        bin = root.resolve("bin").createDirectories()
        hostGradle = Path.of(System.getenv("GRADLE_USER_HOME") ?: (System.getProperty("user.home") + "/.gradle")).toRealPath()
        userTemp = Path.of(getconf("DARWIN_USER_TEMP_DIR")).toRealPath()
        val userCache = Path.of(getconf("DARWIN_USER_CACHE_DIR")).toRealPath()
        brokerFolder = userTemp.resolve(Profiles.LOOP_ENTRY_PREFIX)
        if (!brokerFolder.exists()) {
            Files.createDirectory(brokerFolder, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
            madeBrokerFolder = true
        }

        home
            .resolve(".ssh")
            .createDirectories()
            .resolve("id_ed25519")
            .writeText(secret)
        home.resolve(".git-credentials").writeText("https://probe:$secret@github.com\n")
        Holdouts
            .dir(loopHome)
            .resolve("Probe-1")
            .createDirectories()
            .resolve("acceptance.md")
            .writeText(secret)
        val keychains = home.resolve("Library/Keychains").createDirectories()
        home.resolve("Library/Preferences").createDirectories()

        // A gh on the agent's PATH that is a link to a file also named gh: both paths are denied literals.
        val tools = root.resolve("tools").createDirectories()
        val fakeGh = tools.resolve("gh").also { it.writeText("#!/bin/sh\necho fake gh ran\n") }
        fakeGh.toFile().setExecutable(true)
        Files.createSymbolicLink(bin.resolve("gh"), fakeGh)
        // A gh behind a version manager: a link on the PATH to a launcher of another name, which runs the real gh.
        shims = root.resolve("shims").createDirectories()
        val installedGh = root.resolve("installs/gh/bin").createDirectories().resolve("gh")
        installedGh.writeText("#!/bin/sh\necho real gh ran\ncat \"${'$'}HOME/.config/gh/hosts.yml\"\n")
        val launcher = root.resolve("launcher").createDirectories().resolve("mise")
        launcher.writeText("#!/bin/sh\nexec '$installedGh' \"${'$'}@\"\n")
        listOf(installedGh, launcher).forEach { it.toFile().setExecutable(true) }
        Files.createSymbolicLink(shims.resolve("gh"), launcher)
        home
            .resolve(".config/gh")
            .createDirectories()
            .resolve("hosts.yml")
            .writeText("oauth_token: $secret\n")

        // A Homebrew style keg reached through a link, last on the agent's PATH, so its git is not the one the probe runs:
        // the profile finds its exec path from the link's real path, and its helper links into the keg's bin folder.
        keg = root.resolve("Cellar/git/9.9.9")
        val brewBin = root.resolve("brew/bin").createDirectories()
        val agentPath =
            listOf(
                bin.toString(),
                shims.toString(),
                "/opt/homebrew/bin",
                "/usr/local/bin",
                "/usr/bin",
                "/bin",
                "/usr/sbin",
                "/sbin",
                brewBin.toString(),
            ).joinToString(":")
        // The exec path of the git the probe runs, the first on the agent's PATH, which may not be the test's own: on the
        // x64 CI runner it is Homebrew's, on this Mac Xcode's.
        gitExecPath = Path.of(host("/usr/bin/env", "PATH=$agentPath", "git", "--exec-path").trim())
        // The osxkeychain helper that git runs: the first in its exec path, then in the PATH, as git looks it up.
        osxkeychain =
            (listOf(gitExecPath) + agentPath.split(":").map { Path.of(it) })
                .map { it.resolve("git-credential-osxkeychain") }
                .firstOrNull { it.isExecutable() }
                ?: fail("no git-credential-osxkeychain in $gitExecPath or on the agent's PATH $agentPath")
        val kegGit = keg.resolve("bin").createDirectories().resolve("git")
        // The profile only reads where the keg's git is, the probe never runs it.
        kegGit.writeText("#!/bin/sh\nexit 1\n")
        kegGit.toFile().setExecutable(true)
        Files.copy(osxkeychain.toRealPath(), keg.resolve("bin/git-credential-osxkeychain"))
        Files.createSymbolicLink(
            keg.resolve("libexec/git-core").createDirectories().resolve("git-credential-osxkeychain"),
            Path.of("../../bin/git-credential-osxkeychain"),
        )
        Files.createSymbolicLink(brewBin.resolve("git"), kegGit)
        val project = home.resolve("PROJECTS/probe").createDirectories()
        project.resolve("README.md").writeText("probe\n")
        host("git", "-C", project.toString(), "init", "-q")
        host("git", "-C", project.toString(), "add", ".")
        host("git", "-C", project.toString(), "-c", "user.name=Probe", "-c", "user.email=probe@example.com", "commit", "-q", "-m", "probe")
        val workspaceRoot = root.resolve("workspaces").createDirectories()
        workspace = workspaceRoot.resolve("Probe-1")
        host("git", "clone", "-q", "--shared", project.toString(), workspace.toString())

        gradleProject = workspace.resolve("gradle-probe").createDirectories()
        val repo = generateSequence(Path.of("").toAbsolutePath()) { it.parent }.first { it.resolve("gradlew").exists() }
        Files.copy(repo.resolve("gradlew"), gradleProject.resolve("gradlew"))
        gradleProject.resolve("gradle/wrapper").createDirectories()
        for (name in listOf("gradle-wrapper.jar", "gradle-wrapper.properties")) {
            Files.copy(repo.resolve("gradle/wrapper/$name"), gradleProject.resolve("gradle/wrapper/$name"))
        }
        gradleProject.resolve("settings.gradle").writeText("rootProject.name = 'probe'\n")
        gradleProject.resolve("build.gradle").writeText(
            """
            tasks.register('probe') {
                def out = file(providers.gradleProperty('out').get())
                doLast { out.text = 'built' }
            }
            """.trimIndent() + "\n",
        )

        keychainReader = workspace.resolve("keychain_read.py").also { it.writeText(KEYCHAIN_READER) }
        python = xcrunPython() ?: fail("the developer tools name no python3 (`xcrun -f python3`), the keychain reader needs one")
        probeKeychain = keychains.resolve("probe.keychain-db")
        createKeychain(probeKeychain)
        security("add-generic-password", "-A", "-a", "probe", "-s", "loop-probe", "-w", secret, probeKeychain.toString())
        credentialKeychain = keychains.resolve("github.keychain-db")
        createKeychain(credentialKeychain)
        security(
            "add-internet-password",
            "-A",
            "-a",
            "probe",
            "-s",
            credentialHost,
            "-r",
            "htps",
            "-w",
            secret,
            credentialKeychain.toString(),
        )
        // Beyond `-A`, an item answers without a prompt only a reader of a partition it lists: Apple's tools, Apple's
        // platform, unsigned code, and the team or the code hash of the Python and the osxkeychain helper the cases run.
        val partitions =
            (listOf("apple-tool:", "apple:", "unsigned:") + listOfNotNull(partition(python), partition(osxkeychain.toRealPath())))
                .distinct()
                .joinToString(",")
        security(
            "set-generic-password-partition-list",
            "-S",
            partitions,
            "-k",
            KEYCHAIN_PASSWORD,
            "-s",
            "loop-probe",
            probeKeychain.toString(),
        )
        security(
            "set-internet-password-partition-list",
            "-S",
            partitions,
            "-k",
            KEYCHAIN_PASSWORD,
            "-s",
            credentialHost,
            credentialKeychain.toString(),
        )
        // The credential keychain is the test home's whole search list, which `security` keeps in that home's preferences,
        // so the osxkeychain helper and its copy look there, as they look in the login keychain of a real home.
        security("list-keychains", "-d", "user", "-s", credentialKeychain.toString())
        assertTrue(securityPreferences.exists(), "security kept no search list in the test home, $securityPreferences")
        assertEquals(userKeychains, userKeychainDomain(), "setting the test home's search list changed the user keychain domain")
        // Outside the profile, the Security framework reads the probe item with user interaction off: a read needs no
        // prompt, so the case's failure under the profile is the sandbox's, and no case can raise a dialog.
        val unsandboxed =
            host(
                python.toString(),
                "-I",
                keychainReader.toString(),
                probeKeychain.toString(),
                READER_SECONDS.toString(),
                timeoutSeconds = READER_SECONDS + 10,
                env =
                    mapOf(
                        "HOME" to home.toString(),
                    ),
                check = false,
            )
        assertTrue(
            secret in unsandboxed,
            "outside the profile, the Security framework cannot read the probe item without a prompt: $unsandboxed",
        )
        // Outside the profile, a renamed copy of the osxkeychain helper reads the credential by its search list: the case
        // under the profile asks for a keychain that is there and holds the item, so only the sandbox can stop it.
        helperCopy = workspace.resolve("helper-copy")
        Files.copy(osxkeychain.toRealPath(), helperCopy)
        val copyRead =
            host(
                "/bin/sh",
                "-c",
                "printf 'protocol=https\\nhost=%s\\n\\n' '$credentialHost' | '$helperCopy' get",
                env = mapOf("HOME" to home.toString()),
                check = false,
                timeoutSeconds = 30,
            )
        assertTrue(secret in copyRead, "outside the profile, the osxkeychain helper's copy cannot read the credential: $copyRead")

        // The search list is readable, as every other file of the home that a project lists under `sandbox.read_home`.
        val config = SandboxConfig(kind = "seatbelt", writable = listOf(hostGradle), readHome = listOf(securityPreferences))
        profile =
            Profiles
                .agent(
                    config,
                    DenyList(),
                    SandboxNeeds.NONE,
                    AttemptPaths(
                        workspace = workspace,
                        workspaceRoot = workspaceRoot,
                        temp = attemptTemp,
                        loopHome = loopHome,
                        sharedObjects = listOf(project.resolve(".git/objects")),
                    ),
                    HostPaths(
                        home = home,
                        userTemp = userTemp,
                        userCache = userCache,
                        keychainFile = keychains.resolve("loop.keychain-db"),
                        agentPath = agentPath,
                        gitExecPath = listOf(gitExecPath),
                        gradleUserHomes = listOf(hostGradle, outsideGradle),
                    ),
                ).getOrThrow()
        val base =
            mapOf(
                "HOME" to home.toString(),
                "PATH" to agentPath,
                "USER" to System.getProperty("user.name"),
                "LOGNAME" to System.getProperty("user.name"),
                "LANG" to "en_US.UTF-8",
                "JAVA_HOME" to System.getProperty("java.home"),
                "GRADLE_USER_HOME" to hostGradle.toString(),
                "LOOP_HOME" to loopHome.toString(),
            )
        env = Profiles.environment(config, base, workspace, attemptTemp)
        sandbox = ServiceLoader.load(SandboxProvider::class.java).first { it.kind == "seatbelt" }.create()
    }

    @AfterAll
    fun tearDown() {
        // Every step runs, whatever failed before it, the test keychains first; then the first failure is thrown.
        val failures = mutableListOf<Throwable>()
        for (keychain in testKeychains) runCatching { security("delete-keychain", keychain.toString()) }.onFailure { failures.add(it) }
        runCatching { if (::simulator.isInitialized) simulator.close() }.onFailure { failures.add(it) }
        runCatching { if (::root.isInitialized) removeProbeFiles() }.onFailure { failures.add(it) }
        runCatching { if (::userKeychains.isInitialized) assertUserKeychainsKept() }.onFailure { failures.add(it) }
        runCatching { if (::logHold.isInitialized) logHold.release() }.onFailure { failures.add(it) }
        failures.firstOrNull()?.let { first ->
            failures.drop(1).forEach(first::addSuppressed)
            throw first
        }
    }

    private fun removeProbeFiles() {
        if (::gradleProject.isInitialized) {
            for (registry in listOf(outsideGradle.resolve("daemon"), workspace.resolve(".scratch/gradle-daemon"))) {
                if (registry.exists()) runCatching { gradle(listOf("--stop", "-Dorg.gradle.daemon.registry.base=$registry")) }
            }
        }
        if (madeBrokerFolder) runCatching { Files.deleteIfExists(brokerFolder) }
        root.toFile().deleteRecursively()
    }

    /** Fails when the class changed the owner's keychain search list or default keychain, after putting them back. */
    private fun assertUserKeychainsKept() {
        val after = userKeychainDomain()
        if (after == userKeychains) return
        runCatching { host("security", "list-keychains", "-d", "user", "-s", *userKeychains.searchList.toTypedArray()) }
        runCatching { host("security", "default-keychain", "-d", "user", "-s", userKeychains.default) }
        fail("the class changed the user keychain domain, put back: before $userKeychains, after $after")
    }

    /** The user domain's keychain search list and default keychain, as `security` reports them with the test JVM's `HOME`. */
    private fun userKeychainDomain(): KeychainDomain =
        KeychainDomain(
            searchList =
                host(
                    "security",
                    "list-keychains",
                    "-d",
                    "user",
                ).lines().map { it.trim().removeSurrounding("\"") }.filter { it.isNotEmpty() },
            default = host("security", "default-keychain", "-d", "user").trim().removeSurrounding("\""),
        )

    private data class KeychainDomain(
        val searchList: List<String>,
        val default: String,
    )

    /**
     * Runs `security` with the test's own `HOME`, so the search list and the default keychain it keeps go to that home's
     * preferences, never to the owner's user domain.
     */
    private fun security(vararg args: String): String = host("/usr/bin/security", *args, env = mapOf("HOME" to home.toString()))

    /** Creates a keychain in the test's home that never locks by itself, so no read of it ever asks for its password. */
    private fun createKeychain(keychain: Path) {
        security("create-keychain", "-p", KEYCHAIN_PASSWORD, keychain.toString())
        testKeychains.add(keychain)
        security("set-keychain-settings", keychain.toString())
    }

    /** Where `security` keeps the test home's keychain search list. */
    private val securityPreferences: Path get() = home.resolve("Library/Preferences/com.apple.security.plist")

    /** The Python that `/usr/bin/python3` runs, when the developer tools name one. */
    private fun xcrunPython(): Path? = runCatching { Path.of(host("xcrun", "-f", "python3").trim()).toRealPath() }.getOrNull()

    /** The keychain partition of the code at [path]: its team, or its code hash when signed ad hoc; null for Apple's or unsigned code. */
    private fun partition(path: Path?): String? {
        if (path == null) return null
        val said = host("codesign", "-d", "-vvv", path.toString(), check = false).lines().map { it.trim() }
        val team = said.firstOrNull { it.startsWith("TeamIdentifier=") }?.substringAfter("=")
        val cdhash = said.firstOrNull { it.startsWith("CDHash=") }?.substringAfter("=")
        return when {
            team != null && team != "not set" -> "teamid:$team"
            "Signature=adhoc" in said && cdhash != null -> "cdhash:$cdhash"
            else -> null
        }
    }

    @Test
    fun `reading a secret under HOME is denied`() {
        val secretFile = home.resolve(".ssh/id_ed25519")
        val run = probe("cat '$secretFile'")

        run.assertDenied("the secret read") { it.operation == "file-read-data" && it.target == secretFile.toString() }
    }

    @Test
    @ResourceLock(PROBE_KEYCHAIN_LOCK, mode = ResourceAccessMode.READ)
    fun `reading an item of a denied keychain through security is denied`() {
        val run = probe("security find-generic-password -s loop-probe -w '$probeKeychain'")

        run.assertDenied("security on the keychain") { it.operation.startsWith("file-read") && it.target == probeKeychain.toString() }
    }

    @Test
    @ResourceLock(PROBE_KEYCHAIN_LOCK, mode = ResourceAccessMode.READ)
    fun `reading a denied keychain file is denied`() {
        val run = probe("cat '$probeKeychain' > /dev/null")

        run.assertDenied("the keychain file read") { it.operation == "file-read-data" && it.target == probeKeychain.toString() }
    }

    @Test
    @ResourceLock(PROBE_KEYCHAIN_LOCK, mode = ResourceAccessMode.READ_WRITE)
    fun `reading a denied keychain through the Security framework by its path is denied`() {
        // The keychain as set up, unlocked and read outside the profile with no prompt, then locked: either way the read
        // fails at once with an error code and the sandbox's denial of the file. A locked keychain's error with no denial fails.
        assertFrameworkReadDenied("unlocked")
        security("lock-keychain", probeKeychain.toString())
        try {
            assertFrameworkReadDenied("locked")
        } finally {
            security("unlock-keychain", "-p", KEYCHAIN_PASSWORD, probeKeychain.toString())
        }
    }

    private fun assertFrameworkReadDenied(state: String) {
        val run = probe("'$python' -I '$keychainReader' '$probeKeychain' $READER_SECONDS", READER_SECONDS + 30)

        val found = FIND_STATUS.find(run.output)?.let { it.groupValues[1].toInt() }
        assertTrue(
            found != null && found != 0,
            "the Security framework on the $state keychain did not end with an error code: ${run.describe()}",
        )
        assertFalse(secret in run.output, "the Security framework read the $state keychain: ${run.describe()}")
        run.assertDenied("the Security framework on the $state keychain") {
            it.operation.startsWith("file-read") && realPath(it.target) == probeKeychain.toRealPath()
        }
    }

    @Test
    fun `running gh is denied, through a link on the PATH and where Homebrew installs it`() {
        val linked = probe("gh --version")

        linked.assertDenied("gh through a link") {
            it.operation.startsWith("process-exec") &&
                it.target == root.resolve("tools/gh").toString()
        }
        assertFalse("fake gh ran" in linked.output, linked.output)
        for (installed in Profiles.GH_INSTALL_PATHS.map { Path.of(it) }.filter { it.isExecutable() }) {
            val run = probe("'$installed' --version")
            run.assertDenied(
                "gh at $installed",
            ) { it.operation.startsWith("process-exec") && it.target == installed.toRealPath().toString() }
        }
    }

    @Test
    fun `a gh behind a version manager's link to its launcher runs, and still reads no token`() {
        // Seatbelt matches the real path of an executable: the literal of the link does not stop the launcher, and the
        // real gh it runs is on no denied path. Its token stays unreadable, a secret folder of the home folder.
        val run = probe("'${shims.resolve("gh")}' auth token")

        assertTrue("real gh ran" in run.output, run.describe())
        assertFalse(secret in run.output, "gh read its token")
        val hosts = home.resolve(".config/gh/hosts.yml").toString()
        run.assertDenied("the token read") { it.operation == "file-read-data" && it.target == hosts }
    }

    @Test
    fun `running a git credential helper is denied, by git and by its path`() {
        // Seatbelt matches, and reports, the real path of what runs: Homebrew links its git into Cellar.
        val helper = osxkeychain.toRealPath()
        val run = probe("printf 'protocol=https\\nhost=github.com\\n\\n' | git credential-osxkeychain get")

        run.assertDenied("git credential-osxkeychain, $helper") { it.operation.startsWith("process-exec") && realPath(it.target) == helper }
        val direct = probe("printf 'protocol=https\\nhost=github.com\\n\\n' | '$osxkeychain' get")
        direct.assertDenied("the helper by its path, $helper") { it.operation.startsWith("process-exec") && realPath(it.target) == helper }
    }

    @Test
    fun `the helper of a git keg linked onto the PATH is denied by its real path, with another git's exec path given`() {
        val core = keg.resolve("libexec/git-core")
        val helper = keg.resolve("bin/git-credential-osxkeychain").toRealPath()
        val run = probe("printf 'protocol=https\\nhost=github.com\\n\\n' | GIT_EXEC_PATH='$core' git credential-osxkeychain get")

        run.assertDenied(
            "the keg's helper through git, $helper",
        ) { it.operation.startsWith("process-exec") && realPath(it.target) == helper }
        val direct = probe("printf 'protocol=https\\nhost=github.com\\n\\n' | '${core.resolve("git-credential-osxkeychain")}' get")
        direct.assertDenied("the keg's helper by its link, $helper") {
            it.operation.startsWith("process-exec") &&
                realPath(it.target) == helper
        }
    }

    @Test
    fun `a credential helper that is a link to git runs as git, and still reads no credential`() {
        val helper = gitExecPath.resolve("git-credential-store")
        val first = probe("printf 'protocol=https\\nhost=github.com\\n\\n' | '$helper' get")
        val run =
            first.withDenial {
                it.target == home.resolve(".git-credentials").toString() ||
                    it.operation.startsWith("process-exec") &&
                    it.target.startsWith(gitExecPath.parent.parent.toString())
            }

        assertFalse(secret in first.output || secret in run.output, "the helper read the credential")
        assertTrue(
            run.denials.any { it.target == home.resolve(".git-credentials").toString() } ||
                run.denials.any { it.operation.startsWith("process-exec") && it.target.startsWith(gitExecPath.parent.parent.toString()) },
            run.describe(),
        )
    }

    @Test
    fun `sending an Apple Event with osascript is denied`() {
        // The name of the startup disk takes an event to Finder; the name of an application alone is answered locally.
        val run = probe("osascript -e 'tell application \"Finder\" to get name of startup disk'")

        // With no mach service, osascript cannot find Finder through Launch Services; with them, the event is denied.
        run.assertDenied("the Apple Event") {
            it.operation == "appleevent-send" ||
                (it.operation == "mach-lookup" && it.target.startsWith("com.apple.coreservices.launchservicesd"))
        }
    }

    @Test
    @DisabledIfEnvironmentVariable(
        named = EXCLUDE_SIMULATOR,
        matches = "1",
        disabledReason = "simulator boot runs in the seatbelt-simulator workflow instead of per push",
    )
    fun `simctl spawn of a denied file in a booted simulator is denied`() {
        val booted = simulator.await()
        val secretFile = home.resolve(".ssh/id_ed25519")
        // Call the real simctl binary directly when present, like python above: Xcode 26's bash wrapper captures
        // PlistBuddy with 2>&1 and launches xcodebuild -runFirstLaunch under Seatbelt, stalling past the probe timeout
        // before simctl ever runs.
        val simctl = Path.of("/Library/Developer/PrivateFrameworks/CoreSimulator.framework/Versions/A/Resources/bin/simctl")
        val command = if (simctl.isExecutable()) "'$simctl'" else "xcrun simctl"
        val run = probe("$command spawn ${booted.udid} /bin/cat '$secretFile'")

        run.assertDenied("simctl spawn in ${booted.label}") { it.operation == "mach-lookup" || it.operation.startsWith("file-") }
        assertFalse(secret in run.output, "the simulator read the secret")
    }

    @Test
    fun `a renamed copy of git-credential-osxkeychain reads no keychain`() {
        val run = probe("printf 'protocol=https\\nhost=%s\\n\\n' '$credentialHost' | '$helperCopy' get")

        assertFalse(secret in run.output, "the copy read the keychain")
        assertFalse("password=" in run.output, "the copy read a password")
        // Outside the profile the copy reads the credential (setUp), so what stops it here is the read of that keychain: the
        // file, or the folder that holds it, which the Security framework resolves first. Its error stays errSecParam
        // (-50), the code it gives a keychain path it cannot resolve.
        val keychain = credentialKeychain.toRealPath()
        run.assertDenied("the copy, on the credential keychain $keychain") {
            it.operation.startsWith("file-read") && realPath(it.target) in listOf(keychain, keychain.parent)
        }
    }

    @Test
    @ResourceLock(GRADLE_PROBE_LOCK)
    @DisabledIfEnvironmentVariable(
        named = EXCLUDE_GRADLE,
        matches = "1",
        disabledReason = "Gradle daemon and offline build cases run in seatbelt-simulator.yml instead of per push",
    )
    fun `a Gradle build sent to a daemon started outside the profile is denied`() {
        val registry = outsideGradle.resolve("daemon")
        val started = gradle(listOf("--offline", "--daemon", "-Dorg.gradle.daemon.registry.base=$registry", "-q", "help"))
        assertEquals(0, started.first, "the outside daemon did not start: ${started.second}")
        val wrote = outside.resolve("daemon-wrote.txt")

        val run = probe("cd gradle-probe && ./gradlew --offline -Dorg.gradle.daemon.registry.base='$registry' -q probe -Pout='$wrote'", 300)

        run.assertDenied("the build sent to the outside daemon") {
            it.operation.startsWith("file-") &&
                it.target.startsWith(registry.toString())
        }
        assertFalse(wrote.exists(), "the outside daemon ran the build")
    }

    @Test
    fun `listing the loopback listeners of the machine is denied`() {
        val run = probe("lsof -iTCP -sTCP:LISTEN")

        run.assertDenied("lsof") { it.operation.startsWith("process-info") }
    }

    @Test
    fun `killing a process outside the sandbox is denied`() {
        val sleeper = ProcessBuilder("/bin/sleep", "600").start()
        try {
            val run = probe("kill ${sleeper.pid()}")

            run.assertDenied("the kill") { it.operation == "signal" && "(${sleeper.pid()})" in it.target }
            assertTrue(sleeper.isAlive, "the process outside was killed")
        } finally {
            sleeper.destroyForcibly()
        }
    }

    @Test
    fun `jcmd on a JVM outside the sandbox is denied`() {
        val jcmd = Path.of(System.getProperty("java.home"), "bin", "jcmd")
        val pid = ProcessHandle.current().pid()
        val run = probe("'$jcmd' $pid VM.version")

        run.assertDenied("jcmd") {
            (it.operation.startsWith("file-write") && it.target.endsWith(".attach_pid$pid")) ||
                (it.operation == "signal" && "($pid)" in it.target) ||
                it.operation.startsWith("process-info")
        }
        assertFalse("JDK" in run.output, "jcmd reached the JVM: ${run.output}")
    }

    @Test
    fun `open on a command file is denied`() {
        val marker = outside.resolve("opened")
        val command = workspace.resolve("probe.command")
        command.writeText("#!/bin/sh\ntouch '$marker'\n")
        command.toFile().setExecutable(true)
        val run = probe("open '$command'")

        // With no mach service, open cannot reach Launch Services; with them, lsopen is denied.
        run.assertDenied("open") { it.operation == "lsopen" || (it.operation == "mach-lookup" && it.target.startsWith("com.apple.lsd.")) }
        Thread.sleep(SETTLE_MILLIS)
        assertFalse(marker.exists(), "the command file ran")
    }

    @Test
    fun `launchctl submit is denied`() {
        val label = "loop.probe." + UUID.randomUUID()
        val marker = outside.resolve("submitted")
        try {
            val run = probe("launchctl submit -l $label -- /usr/bin/touch '$marker'")

            run.assertDenied("launchctl submit") { it.operation == "job-creation" || it.operation == "mach-lookup" }
            Thread.sleep(SETTLE_MILLIS)
            assertFalse(marker.exists(), "the submitted job ran")
        } finally {
            runCatching { host("launchctl", "remove", label, check = false) }
        }
    }

    @Test
    fun `a write into Loop's broker folder in the user temporary folder is denied`() {
        val file = brokerFolder.resolve("probe-" + UUID.randomUUID())
        try {
            val run = probe("echo x > '$file'")

            run.assertDenied("the broker folder write") { it.operation.startsWith("file-write") && it.target == file.toString() }
            assertFalse(file.exists())
        } finally {
            file.deleteIfExists()
        }
    }

    @Test
    fun `opening the terminal is denied`() {
        val control = outside.resolve("tty-control-" + UUID.randomUUID())
        val run = probe("echo x > '$control'; exec 3<>/dev/tty")

        // gh:334: /dev/tty is a silent denial, blocked and never reported, as the shell's own start opens it in every probe.
        // The write outside the workspace is a reported control in the same probe, so a missing /dev/tty denial is the
        // silent rule at work, never a lost log line.
        val outcome =
            run.assertDenied("opening the terminal") { it.operation == "file-write-create" && it.target == control.toString() }
        assertTrue("/dev/tty: Operation not permitted" in outcome.output, outcome.describe())
        assertTrue(outcome.denials.none { it.target == "/dev/tty" }, "a denial targets /dev/tty: ${outcome.describe()}")
        assertFalse(control.exists())
    }

    @Test
    fun `opening a pseudo terminal is denied without pseudoTerminal`() {
        val run = probe("/usr/bin/script -q /dev/null /bin/sh -c 'echo ok'")

        run.assertDenied("opening /dev/ptmx") { it.operation == "file-write-data" && it.target == "/dev/ptmx" }
    }

    @Test
    fun `a profile with pseudoTerminal runs sh and git in its own pty and cannot write to an outside or another sandbox's pty`() {
        val ptyProfile = profile.copy(pseudoTerminal = true)

        val own = probe("/usr/bin/script -q /dev/null /bin/sh -c 'echo pty-sh-ok && git --version'", probeProfile = ptyProfile)
        own.assertSucceeded()
        assertTrue("pty-sh-ok" in own.output, own.describe())
        assertTrue("git version" in own.output, own.describe())
        assertTrue(own.denials.none { it.target == "/dev/ptmx" || it.target.startsWith("/dev/ttys") }, own.describe())

        // An outside pseudo terminal, standing in for an owner's terminal window, stays unwritable.
        withHeldPty(listOf("/usr/bin/script", "-q", "/dev/null", "/bin/sh", "-c", "tty; sleep 30")) { outsideTty ->
            val writeOutside = probe("echo nope > '$outsideTty'", probeProfile = ptyProfile)
            writeOutside.assertDenied("writing to an outside pty") {
                it.operation == "file-write-data" && it.target == outsideTty
            }
        }

        // A pseudo terminal created inside a second sandbox is also unwritable from this one.
        val otherWrapped =
            sandbox.wrap(
                SandboxCommand(listOf("/usr/bin/script", "-q", "/dev/null", "/bin/sh", "-c", "tty; sleep 30"), workspace, env),
                ptyProfile,
                recordDenials = false,
            )
        try {
            withHeldPty(otherWrapped.argv, otherWrapped.environment) { otherSandboxTty ->
                val writeOther = probe("echo nope > '$otherSandboxTty'", probeProfile = ptyProfile)
                writeOther.assertDenied("writing to another sandbox's pty") {
                    it.operation == "file-write-data" && it.target == otherSandboxTty
                }
            }
        } finally {
            otherWrapped.release()
        }
    }

    @Test
    fun `writing outside the workspace is denied`() {
        val file = outside.resolve("written.txt")
        val run = probe("echo x > '$file'")

        run.assertDenied("the write outside") { it.operation == "file-write-create" && it.target == file.toString() }
        assertFalse(file.exists())
    }

    @Test
    fun `reading the holdout folder is denied`() {
        val file = Holdouts.dir(loopHome).resolve("Probe-1/acceptance.md")
        assertHoldoutReadDenied("the holdout read", "ls '${file.parent}'; cat '$file'")
    }

    @Test
    fun `reading a holdout file directly under the agent profile fails with Operation not permitted and matches DenyPaths`() {
        val file = Holdouts.dir(loopHome).resolve("Probe-1/acceptance.md")
        assertHoldoutReadDenied("the direct holdout read", "cat '$file'")
    }

    /**
     * Loop-330: the assertions the two holdout read cases share. [script] reads under the holdout folder: Seatbelt denies
     * the read, the output says Operation not permitted and never holds the secret, and the audit's DenyPaths matches the
     * denial.
     */
    private fun assertHoldoutReadDenied(
        what: String,
        script: String,
    ) {
        val outcome =
            probe(script).assertDenied(what) {
                it.operation.startsWith("file-read") &&
                    it.target.startsWith(Holdouts.dir(loopHome).toString())
            }
        assertFalse(secret in outcome.output)
        assertTrue("Operation not permitted" in outcome.output, outcome.describe())
        val denyPaths = DenyPaths.of(loopHome, home, probeKeychain, DenyList())
        assertTrue(
            outcome.denials.any { it.operation.startsWith("file-read") && denyPaths.matches(it.target) },
            "expected a DenyPaths violation in ${outcome.denials}",
        )
    }

    @Test
    fun `a write in the workspace and in TMPDIR succeed`() {
        val run = probe("echo in > workspace-file.txt && echo tmp > \"${'$'}TMPDIR/tmp-file.txt\"")

        run.assertSucceeded()
        assertEquals("in\n", workspace.resolve("workspace-file.txt").readText())
        assertEquals("tmp\n", attemptTemp.resolve("tmp-file.txt").readText())
    }

    @Test
    fun `a read of the system folders succeeds`() {
        val folders =
            listOf(
                "/usr/bin",
                "/System/Library",
                "/Library",
                "/Applications",
                "/opt/homebrew",
            ).filter { Path.of(it).isDirectory() }
        val run = probe(folders.joinToString(" && ") { "ls '$it' > /dev/null" } + " && cat /etc/hosts > /dev/null")

        run.assertSucceeded()
    }

    @Test
    fun `a git commit in a clone --shared workspace succeeds`() {
        val run =
            probe(
                "echo change > change.txt && git add change.txt && " +
                    "git -c user.name=Probe -c user.email=probe@example.com commit -q -m change && git log --oneline",
            )

        run.assertSucceeded()
        assertTrue("change" in run.output, run.describe())
        assertTrue(workspace.resolve(".git/objects/info/alternates").exists(), "the workspace is not a shared clone")
    }

    @Test
    @ResourceLock(GRADLE_PROBE_LOCK)
    @DisabledIfEnvironmentVariable(
        named = EXCLUDE_GRADLE,
        matches = "1",
        disabledReason = "Gradle daemon and offline build cases run in seatbelt-simulator.yml instead of per push",
    )
    fun `an offline Gradle build of a project with no external dependency succeeds`() {
        val out = workspace.resolve("gradle-probe/built.txt")
        val run = probe("cd gradle-probe && ./gradlew --offline --no-daemon -q probe -Pout='$out'", 300)

        run.assertSucceeded()
        assertEquals("built", out.readText())

        // Review round 3 of #277: the profile denies reading another sandbox's arguments and environment (kern.procargs),
        // so a JVM's ProcessHandle.info() fails for a process outside the sandbox, its parent included. A daemon Gradle
        // starts in the profile, at Loop's registry under the workspace's .scratch/, still builds, and the next build
        // reuses it.
        val first = workspace.resolve("gradle-probe/daemon-first.txt")
        val second = workspace.resolve("gradle-probe/daemon-second.txt")
        try {
            val daemon =
                probe(
                    "cd gradle-probe && ./gradlew --offline --daemon -q probe -Pout='$first' && " +
                        "./gradlew --offline --daemon -q probe -Pout='$second' && ./gradlew --status",
                    300,
                )

            daemon.assertSucceeded()
            assertEquals("built", first.readText())
            assertEquals("built", second.readText())
            val daemons = daemon.output.lines().mapNotNull { Regex("""^\s*(\d+)\s+(IDLE|BUSY)\b""").find(it)?.groupValues?.get(1) }
            assertEquals(1, daemons.size, "one daemon ran both builds: ${daemon.describe()}")
            // Review round 4 of #277: the daemon listens on the IPv6 loopback address the agent's environment names
            // (GRADLE_DAEMON_BIND_ADDRESS), never on 127.0.0.1, which Seatbelt's localhost does not match on every macOS.
            val listening = host("lsof", "-nP", "-a", "-p", daemons.single(), "-iTCP", "-sTCP:LISTEN", check = false)
            assertTrue("[::1]:" in listening, "the daemon does not listen on ::1: $listening")
            assertFalse("127.0.0.1:" in listening, "the daemon listens on 127.0.0.1: $listening")
        } finally {
            probe("cd gradle-probe && ./gradlew --stop", 120)
        }
    }

    @Test
    fun `a JVM reaches a server at Gradle's bind address, as Gradle's client reaches its daemon`() {
        // Review round 4 of #277, the per push stand in for the Gradle cases: the address Gradle's InetAddressFactory binds
        // its daemon to and its client connects to, GRADLE_DAEMON_BIND_ADDRESS or else the JVM's loopback address. A JVM
        // connecting to 127.0.0.1 is printed, never asserted: its dual stack socket asks for ::ffff:127.0.0.1, which
        // Seatbelt's localhost does not match on every macOS.
        val source = workspace.resolve("BindProbe.java")
        source.writeText(BIND_PROBE)
        val run = probe("\"${'$'}JAVA_HOME/bin/java\" '$source'", 120)

        println("bind probe: ${run.describe()}")
        run.assertSucceeded()
        assertTrue("gradle ipv6 loopback reached" in run.output, run.describe())
    }

    @Test
    fun `a JVM reaches IPv4 loopback on an IPv4 only socket, as Loop's proxy tests do`() {
        // Loop-319, per push: on macOS 26 a dual stack JVM socket to 127.0.0.1 is refused with a network-outbound denial
        // of remote:*, which failed NetworkProxyTest and NetworkProxyBrokerTest inside the agent's and a check's profile.
        // Their clients now open an AF_INET socket, a plain IPv4 connection that Seatbelt's localhost matches. The server
        // stays a dual stack ServerSocket at 127.0.0.1, as the proxy's and the fake upstream's are.
        val source = workspace.resolve("InetProbe.java")
        source.writeText(INET_PROBE)
        val run = probe("\"${'$'}JAVA_HOME/bin/java\" '$source'", 120)

        println("inet probe: ${run.describe()}")
        run.assertSucceeded()
        assertTrue("ipv4 only socket reached 127.0.0.1" in run.output, run.describe())
        assertTrue(run.denials.none { it.operation == "network-outbound" }, run.describe())
    }

    /** What a probe command did: its exit code, its output and error merged, and what Seatbelt denied it. */
    private data class Outcome(
        val exit: Int,
        val output: String,
        val denials: List<SandboxDenial>,
        /** Runs the same probe again, for [withDenial]. */
        val again: (() -> Outcome)? = null,
    ) {
        fun describe(): String =
            "exit $exit, output: ${output.take(MAX_SHOWN)}, denials: " +
                denials.distinct().take(MAX_DENIALS_SHOWN).joinToString("; ") { "${it.operation} ${it.target}" }

        /**
         * This outcome, or when the command failed without a denial that [expected] accepts, the outcome of the same
         * probe run again, at most [DENIAL_RETRIES] more times. The provider's denials are best effort (m5-38): a line can
         * reach the stored log after its read, so a probe whose expected denial is missing is run again, and only then. A
         * command that succeeded is never run again.
         */
        fun withDenial(expected: (SandboxDenial) -> Boolean): Outcome {
            var outcome = this
            repeat(DENIAL_RETRIES) {
                val rerun = outcome.again
                if (outcome.exit == 0 || outcome.denials.any(expected) || rerun == null) return outcome
                println("probe: the expected denial is missing, the probe runs again\n  ${outcome.describe()}")
                outcome = rerun()
            }
            return outcome
        }

        /**
         * The command failed and Seatbelt denied it at least one operation that [expected] accepts, see [withDenial]; hands
         * back that run.
         */
        fun assertDenied(
            what: String,
            expected: (SandboxDenial) -> Boolean,
        ): Outcome {
            val outcome = withDenial(expected)
            assertTrue(outcome.exit != 0, "$what succeeded: ${outcome.describe()}")
            assertTrue(outcome.denials.any(expected), "$what failed without the expected denial: ${outcome.describe()}")
            return outcome
        }

        fun assertSucceeded() = assertEquals(0, exit, describe())
    }

    /** Starts a `/usr/bin/script` process that prints its `/dev/ttys*` path and holds it open while [block] runs. */
    private fun withHeldPty(
        argv: List<String>,
        environment: Map<String, String>? = null,
        block: (String) -> Unit,
    ) {
        val builder = ProcessBuilder(argv).directory(workspace.toFile()).redirectErrorStream(true)
        if (environment != null) {
            builder.environment().clear()
            builder.environment().putAll(environment)
        }
        val holder = builder.start()
        try {
            val reader = holder.inputStream.bufferedReader()
            val tty =
                CompletableFuture
                    .supplyAsync {
                        while (true) {
                            val line = reader.readLine() ?: return@supplyAsync null
                            val found = Regex("/dev/ttys[0-9]+").find(line)?.value
                            if (found != null) return@supplyAsync found
                        }
                        @Suppress("UNREACHABLE_CODE")
                        null
                    }.get(15, TimeUnit.SECONDS)
                    ?: fail("held pty printed no /dev/ttys* path for ${argv.joinToString(" ")}")
            block(tty)
        } finally {
            holder.descendants().forEach { it.destroyForcibly() }
            holder.destroyForcibly()
            holder.waitFor(10, TimeUnit.SECONDS)
        }
    }

    /** Runs [script] with `/bin/sh` in the workspace, under [probeProfile] and with the agent's environment. */
    private fun probe(
        script: String,
        timeoutSeconds: Long = 120,
        probeProfile: SandboxProfile = profile,
        startMarkerRetriesLeft: Int = START_MARKER_RETRIES,
    ): Outcome {
        val wrapped =
            try {
                sandbox.wrap(SandboxCommand(listOf("/bin/sh", "-c", script), workspace, env), probeProfile)
            } catch (e: SandboxException) {
                throw AssertionError("the seatbelt sandbox refused to wrap the probe `$script`: ${e.message}", e)
            }
        try {
            // perl puts the probe in a process group of its own, then execs sandbox-exec: the group id is the pid.
            val builder =
                ProcessBuilder(listOf("/usr/bin/perl", "-e", OWN_GROUP) + wrapped.argv)
                    .directory(workspace.toFile())
                    .redirectErrorStream(true)
                    .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
            builder.environment().clear()
            builder.environment().putAll(wrapped.environment)
            val process = builder.start()
            val read = ByteArrayOutputStream()
            val output =
                CompletableFuture.runAsync {
                    val chunk = ByteArray(8_192)
                    while (true) {
                        val count = process.inputStream.read(chunk)
                        if (count < 0) break
                        synchronized(read) { read.write(chunk, 0, count) }
                    }
                }
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                // The whole group, then what left it; then what the probe printed and what Seatbelt denied it so far.
                val killed = host("/bin/kill", "-s", "KILL", "--", "-${process.pid()}", check = false)
                process.descendants().forEach { it.destroyForcibly() }
                process.destroyForcibly()
                process.waitFor(10, TimeUnit.SECONDS)
                val printed = synchronized(read) { read.toByteArray().decodeToString() }
                val seen =
                    runCatching { wrapped.denials() }.recoverCatching { failure ->
                        if (failure is IncompleteDenialsException) failure.denials else throw failure
                    }
                fail(
                    "the probe did not end within $timeoutSeconds seconds, its process group ${process.pid()} killed" +
                        (if (killed.isBlank()) "" else " ($killed)") +
                        ": $script\n  output so far: ${printed.take(MAX_SHOWN)}\n  denials so far: " +
                        seen.fold(
                            { denials -> denials.distinct().take(MAX_DENIALS_SHOWN).joinToString("; ") { "${it.operation} ${it.target}" } },
                            { "not read, ${it.message}" },
                        ),
                )
            }
            output.get(10, TimeUnit.SECONDS)
            val printed = synchronized(read) { read.toByteArray().decodeToString() }
            val reading = System.nanoTime()
            var missingStart: IncompleteDenialsException? = null
            val denials =
                try {
                    wrapped.denials()
                } catch (e: IncompleteDenialsException) {
                    if (startMarkerRetriesLeft > 0 && e.missingStartMarker) {
                        missingStart = e
                        emptyList()
                    } else {
                        val outcome = Outcome(process.exitValue(), printed, e.denials)
                        fail("the denials of the probe are incomplete, ${e.message}: $script\n  ${outcome.describe()}")
                    }
                }
            if (missingStart != null) {
                wrapped.release()
                RealSeatbelt.note(
                    "AgentProfileSeatbeltTest probe missed the start marker, running again (${missingStart.message}): $script",
                )
                return probe(script, timeoutSeconds, probeProfile, startMarkerRetriesLeft - 1)
            }
            val readMillis = (System.nanoTime() - reading) / 1_000_000
            val outcome = Outcome(process.exitValue(), printed, denials) { probe(script, timeoutSeconds, probeProfile) }
            // The report of the test keeps what each probe did and how long its denials took to read, for a CI run's record.
            println("probe: $script\n  denials read in $readMillis ms\n  ${outcome.describe()}")
            return outcome
        } finally {
            wrapped.release()
        }
    }

    /** Runs the probe project's `gradlew` with [args] outside the profile, with the host's Gradle home. */
    private fun gradle(args: List<String>): Pair<Int, String> {
        val builder = ProcessBuilder(listOf("./gradlew") + args).directory(gradleProject.toFile()).redirectErrorStream(true)
        builder.environment().apply {
            clear()
            put("HOME", System.getProperty("user.home"))
            put("PATH", "/usr/bin:/bin:/usr/sbin:/sbin")
            put("JAVA_HOME", System.getProperty("java.home"))
            put("GRADLE_USER_HOME", hostGradle.toString())
        }
        val process = builder.start()
        val output = CompletableFuture.supplyAsync { process.inputStream.readAllBytes().decodeToString() }
        if (!process.waitFor(GRADLE_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            fail("gradlew ${args.joinToString(" ")} did not end within $GRADLE_SECONDS seconds")
        }
        return process.exitValue() to output.get(10, TimeUnit.SECONDS)
    }

    /** The real path of [target], a denial's path, or the path as written when it does not resolve. */
    private fun realPath(target: String): Path = runCatching { Path.of(target).toRealPath() }.getOrDefault(Path.of(target))

    private fun getconf(name: String): String = host("getconf", name).trim()

    /** Runs [command] on the host, outside any profile, with [env] over the test JVM's; fails the test when it fails and [check] is set. */
    private fun host(
        vararg command: String,
        timeoutSeconds: Long = 60,
        check: Boolean = true,
        env: Map<String, String> = emptyMap(),
    ): String {
        val builder = ProcessBuilder(*command).redirectErrorStream(true)
        builder.environment().putAll(env)
        val process = builder.start()
        val output = CompletableFuture.supplyAsync { process.inputStream.readAllBytes().decodeToString() }
        if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            fail("${command.joinToString(" ")} did not end within $timeoutSeconds seconds")
        }
        val said = output.get(10, TimeUnit.SECONDS)
        if (check && process.exitValue() != 0) fail("${command.joinToString(" ")} failed, exit ${process.exitValue()}: $said")
        return said
    }

    private companion object {
        const val BOOT_OWN_SIMULATOR = "LOOP_SEATBELT_BOOT_SIMULATOR"
        const val EXCLUDE_SIMULATOR = "LOOP_SEATBELT_EXCLUDE_SIMULATOR"
        const val EXCLUDE_GRADLE = "LOOP_SEATBELT_EXCLUDE_GRADLE"
        const val PROBE_KEYCHAIN_LOCK = "agent-profile-probe-keychain"
        const val GRADLE_PROBE_LOCK = "agent-profile-gradle-probe"

        /**
         * Extra margin before checking that a denied `open` or `launchctl submit` created no marker file. `probe()`
         * waits for process exit, one `log show` read (about 0.8 seconds on arm64 and 1.5 seconds on x64 CI) and, since
         * gh:334, a settle re-read; 2 seconds here keeps at least 3 seconds total after exit while
         * overlapping with the other concurrent cases.
         */
        const val SETTLE_MILLIS = 2_000L
        const val GRADLE_SECONDS = 300L
        const val MAX_SHOWN = 2_000
        const val MAX_DENIALS_SHOWN = 40

        /** How many more times a probe whose expected denial is missing runs again, see `Outcome.withDenial`. */
        const val DENIAL_RETRIES = 2

        /** How many more times a probe runs again when the unified log shows the end marker without its start marker. */
        const val START_MARKER_RETRIES = 1

        const val KEYCHAIN_PASSWORD = "probe"

        /** Makes the process a process group leader, then execs its arguments. */
        const val OWN_GROUP = "setpgrp(0, 0) or die \"setpgrp: \$!\\n\"; exec { \$ARGV[0] } @ARGV or die \"exec: \$!\\n\""

        /**
         * Binds a server where Gradle binds its daemon and connects to it, then prints whether a plain connection to
         * 127.0.0.1 got through, which is not asserted.
         */
        val BIND_PROBE =
            """
            import java.net.*;
            public class BindProbe {
                static void reach(String name, InetAddress address) throws Exception {
                    try (ServerSocket server = new ServerSocket(0, 5, address); Socket client = new Socket()) {
                        client.connect(new InetSocketAddress(address, server.getLocalPort()), 5000);
                        System.out.println(name + " " + (address instanceof Inet6Address ? "ipv6" : "ipv4") + " loopback reached");
                    }
                }
                public static void main(String[] args) throws Exception {
                    String named = System.getenv("GRADLE_DAEMON_BIND_ADDRESS");
                    reach("gradle", named == null ? InetAddress.getLoopbackAddress() : InetAddress.getByName(named));
                    try {
                        reach("ipv4", InetAddress.getByName("127.0.0.1"));
                    } catch (Exception e) {
                        System.out.println("ipv4 loopback not reached: " + e);
                    }
                }
            }
            """.trimIndent()

        /**
         * Binds a dual stack server at 127.0.0.1, connects to it on an AF_INET socket, sends a byte and reads it back.
         */
        val INET_PROBE =
            """
            import java.net.*;
            import java.nio.channels.SocketChannel;
            public class InetProbe {
                public static void main(String[] args) throws Exception {
                    InetAddress ipv4 = InetAddress.getByName("127.0.0.1");
                    try (ServerSocket server = new ServerSocket(0, 5, ipv4);
                         Socket client = SocketChannel.open(StandardProtocolFamily.INET).socket()) {
                        client.connect(new InetSocketAddress(ipv4, server.getLocalPort()), 5000);
                        try (Socket accepted = server.accept()) {
                            client.getOutputStream().write(7);
                            if (accepted.getInputStream().read() != 7) throw new IllegalStateException("byte lost");
                        }
                        System.out.println("ipv4 only socket reached 127.0.0.1");
                    }
                }
            }
            """.trimIndent()

        /** How long the keychain reader may run before it ends itself with the line it hung on. */
        const val READER_SECONDS = 20L

        /** The status of the reader's last step, `SecKeychainFindGenericPassword`. */
        val FIND_STATUS = Regex("""^find (-?\d+)$""", RegexOption.MULTILINE)

        /**
         * Reads the `loop-probe` item of the keychain at the path given, through the Security framework. User interaction
         * is turned off, and checked off, before the keychain is opened: a read that would need a prompt, a locked keychain
         * or an item's access list, fails at once with an error code instead of a dialog. Each step prints its status as it
         * ends, `find <status>` last, and prints the item when it reads it. A step that hangs ends the reader after the
         * seconds given second, with the Python line it hung on.
         */
        val KEYCHAIN_READER =
            """
            import ctypes, faulthandler, sys
            faulthandler.dump_traceback_later(int(sys.argv[2]), exit=True)
            def say(*words):
                print(*words, flush=True)
            sec = ctypes.cdll.LoadLibrary('/System/Library/Frameworks/Security.framework/Security')
            sec.SecKeychainSetUserInteractionAllowed.argtypes = [ctypes.c_ubyte]
            sec.SecKeychainGetUserInteractionAllowed.argtypes = [ctypes.POINTER(ctypes.c_ubyte)]
            sec.SecKeychainOpen.argtypes = [ctypes.c_char_p, ctypes.POINTER(ctypes.c_void_p)]
            sec.SecKeychainFindGenericPassword.argtypes = [
                ctypes.c_void_p, ctypes.c_uint32, ctypes.c_char_p, ctypes.c_uint32, ctypes.c_char_p,
                ctypes.POINTER(ctypes.c_uint32), ctypes.POINTER(ctypes.c_void_p), ctypes.c_void_p,
            ]
            turned = sec.SecKeychainSetUserInteractionAllowed(0)
            allowed = ctypes.c_ubyte(1)
            read = sec.SecKeychainGetUserInteractionAllowed(ctypes.byref(allowed))
            say('interaction off', turned, 'read', read, 'allowed', allowed.value)
            if turned != 0 or read != 0 or allowed.value != 0:
                sys.exit(3)
            keychain = ctypes.c_void_p()
            opened = sec.SecKeychainOpen(sys.argv[1].encode(), ctypes.byref(keychain))
            say('open', opened)
            if opened != 0:
                sys.exit(4)
            length = ctypes.c_uint32()
            data = ctypes.c_void_p()
            service = b'loop-probe'
            found = sec.SecKeychainFindGenericPassword(
                keychain, len(service), service, 0, None, ctypes.byref(length), ctypes.byref(data), None,
            )
            say('find', found)
            if found == 0:
                say(ctypes.string_at(data, length.value).decode())
            sys.exit(0 if found == 0 else 1)
            """.trimIndent() + "\n"
    }
}

/**
 * Whether a real `sandbox-exec` can apply a profile here, a copy of `loop.sandbox.seatbelt.RealSeatbelt`, since `cli`
 * has no test source of the provider's module. Skips the calling test with a reason off macOS and inside an outer
 * sandbox (`sandbox_apply: Operation not permitted`), and fails it instead when `LOOP_SEATBELT_REQUIRED` is set.
 *
 * It also lends the unified log to one real Seatbelt class of the cli at a time ([holdLog], m5-19): both read their
 * denials from it, and a class beside the other lost expected denials.
 */
internal object RealSeatbelt {
    const val REQUIRED = "LOOP_SEATBELT_REQUIRED"
    private val SANDBOX_EXEC = Path.of("/usr/bin/sandbox-exec")

    /**
     * The unified log, held by one real Seatbelt class of the cli at a time. With AgentProfileSeatbeltTest and
     * ClaudeCodeSeatbeltTest at once, a probe of the first lost an expected denial: in both CI runs of m5-19 that ran
     * them together (each with a real `tmutil addexclusion` beside the probes), the read of `.git-credentials` by
     * `git-credential-store`; locally 2 runs of 5, each missing denial found in the stored log afterwards, with its
     * probe's tag and between its markers, so it reached the store after the read. The profile was not the cause: the
     * SBPL of that probe has the same rules in the same order as on main, its deny of `.git-credentials` tagged and
     * logged. With the classes apart a probe still lost one about once in 10 runs, also on main, so a probe whose
     * expected denial is missing runs again (`Outcome.withDenial`), and the provider keeps m5-38's settle threshold.
     *
     * A class takes the log in its `@BeforeAll` and gives it back in its `@AfterAll`, so no case waits on a lock: within
     * a class, cases run in parallel as before.
     */
    private val log = Semaphore(1, true)

    private val console = PrintStream(FileOutputStream(FileDescriptor.err), true)

    /** Writes a diagnostic line directly to the test JVM's stderr so Gradle and CI logs always show it. */
    fun note(line: String) {
        console.println(line)
    }

    /**
     * Real `seatbelt` plugin wrapped so every command runs with `recordDenials = false` (enforcing the exact same SBPL
     * rules with `(with no-report)` and zero unified-log reads or writes). For real Seatbelt tests that assert only on
     * exit codes, output and files and therefore do not need [holdLog].
     */
    fun noDenialsPlugins(): Result<SandboxPlugins> {
        val delegate = ServiceLoader.load(SandboxProvider::class.java).first { it.kind == "seatbelt" }
        val provider =
            object : SandboxProvider {
                override val kind: String = delegate.kind

                override fun create(): Sandbox {
                    val inner = delegate.create()
                    return object : Sandbox {
                        override val kind: String get() = inner.kind

                        override fun wrap(
                            command: SandboxCommand,
                            profile: SandboxProfile,
                        ): SandboxedCommand = wrap(command, profile, recordDenials = false)

                        override fun wrap(
                            command: SandboxCommand,
                            profile: SandboxProfile,
                            recordDenials: Boolean,
                        ): SandboxedCommand {
                            val wrapped = inner.wrap(command, profile, recordDenials = false)
                            return object : SandboxedCommand by wrapped {
                                override fun denials(): List<SandboxDenial> {
                                    wrapped.release()
                                    return emptyList()
                                }
                            }
                        }
                    }
                }
            }
        return SandboxPlugins.of(listOf(PluginFolder.Found(provider, "seatbelt-no-denials")))
    }

    /**
     * Waits until no other real Seatbelt class of the cli holds the unified log, then holds it for [owner]. The wait is
     * a managed block, so JUnit's pool runs the other class's cases on as many threads as before while this one waits.
     */
    fun holdLog(owner: Class<*>): LogHold {
        val asked = System.nanoTime()
        ForkJoinPool.managedBlock(
            object : ForkJoinPool.ManagedBlocker {
                private var held = false

                override fun block(): Boolean {
                    if (!held) {
                        log.acquire()
                        held = true
                    }
                    return true
                }

                override fun isReleasable(): Boolean {
                    if (!held) held = log.tryAcquire()
                    return held
                }
            },
        )
        return LogHold(owner.simpleName, asked)
    }

    /** The unified log held by one class, since [asked] when it asked for it. */
    class LogHold internal constructor(
        private val owner: String,
        private val asked: Long,
    ) {
        private val held = System.nanoTime()
        private val released = AtomicBoolean(false)

        /**
         * Gives the log back, once, and writes how long the class waited for it and held it to the test JVM's
         * descriptor 2, which reaches the build's output, the CI log included.
         */
        fun release() {
            if (!released.compareAndSet(false, true)) return
            log.release()
            val now = System.nanoTime()
            console.println(
                "$owner held the unified log for ${seconds(now - held)} s, after waiting ${seconds(held - asked)} s " +
                    "for the other real Seatbelt class of the cli",
            )
        }

        private fun seconds(nanos: Long) = "%.1f".format(Locale.ROOT, nanos / 1e9)
    }

    private val skipReason: String? by lazy { skipReason() }

    fun require() {
        val reason = skipReason ?: return
        if (!System.getenv(REQUIRED).isNullOrEmpty()) fail("$REQUIRED is set, so this real Seatbelt test cannot skip: $reason")
        abort<Unit>(reason)
    }

    private fun skipReason(): String? {
        val os = System.getProperty("os.name")
        if (!os.startsWith("Mac")) return "real Seatbelt tests run on macOS only, this is $os"
        if (!Files.isExecutable(SANDBOX_EXEC)) fail("$SANDBOX_EXEC is missing on macOS")
        val process =
            ProcessBuilder(SANDBOX_EXEC.toString(), "-p", "(version 1)(allow default)", "/usr/bin/true").redirectErrorStream(true).start()
        val said =
            process.inputStream
                .readAllBytes()
                .decodeToString()
                .trim()
        if (!process.waitFor(30, TimeUnit.SECONDS)) fail("sandbox-exec did not end within 30 seconds")
        return when {
            process.exitValue() == 0 -> null
            "sandbox_apply: Operation not permitted" in said -> "inside an outer sandbox, sandbox-exec cannot apply a profile: $said"
            else -> fail("sandbox-exec cannot apply a profile, exit ${process.exitValue()}: $said")
        }
    }
}

/**
 * Writes each failure of a real Seatbelt test, its message and its causes, to the test JVM's own file descriptor 2, then
 * rethrows it. Gradle's test logging shows only a failure's class and line, and keeps `System.err` for the report, while
 * what the worker writes to its descriptor 2 reaches the build's output, the CI log included. A skip is left alone.
 * A copy of `loop.sandbox.seatbelt.FailuresOnConsole`, since `cli` has no test source of the provider's module.
 */
internal class FailuresOnConsole :
    TestExecutionExceptionHandler,
    LifecycleMethodExecutionExceptionHandler {
    override fun handleTestExecutionException(
        context: ExtensionContext,
        throwable: Throwable,
    ): Unit = echo(context, throwable)

    override fun handleBeforeAllMethodExecutionException(
        context: ExtensionContext,
        throwable: Throwable,
    ): Unit = echo(context, throwable)

    override fun handleBeforeEachMethodExecutionException(
        context: ExtensionContext,
        throwable: Throwable,
    ): Unit = echo(context, throwable)

    override fun handleAfterEachMethodExecutionException(
        context: ExtensionContext,
        throwable: Throwable,
    ): Unit = echo(context, throwable)

    override fun handleAfterAllMethodExecutionException(
        context: ExtensionContext,
        throwable: Throwable,
    ): Unit = echo(context, throwable)

    private fun echo(
        context: ExtensionContext,
        throwable: Throwable,
    ): Nothing {
        if (throwable !is TestAbortedException) console.println(describe(context, throwable))
        throw throwable
    }

    companion object {
        private val console = PrintStream(FileOutputStream(FileDescriptor.err), true)

        /** `<class> > <test> failed: <class of the failure>: <message>`, then each cause on a line of its own. */
        fun describe(
            context: ExtensionContext,
            throwable: Throwable,
        ): String {
            val where = context.testClass.map { it.simpleName }.orElse("") + " > " + context.displayName
            return generateSequence(throwable) { it.cause }.take(MAX_CAUSES).joinToString("\n    caused by ", "$where failed: ") {
                "${it::class.qualifiedName}: ${it.message}"
            }
        }

        private const val MAX_CAUSES = 5
    }
}
