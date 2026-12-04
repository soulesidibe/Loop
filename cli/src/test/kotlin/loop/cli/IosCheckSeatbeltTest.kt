package loop.cli

import kotlinx.coroutines.runBlocking
import loop.api.ResourceDeclaration
import loop.api.SandboxDenial
import loop.api.SandboxProvider
import loop.core.sandbox.CheckResources
import loop.core.sandbox.CheckSandbox
import loop.core.sandbox.DenyList
import loop.core.sandbox.SandboxConfig
import loop.core.verify.CheckResult
import loop.core.verify.CoreCheckRunner
import loop.core.workflow.CheckConfig
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.condition.DisabledIfEnvironmentVariable
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.ServiceLoader
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * m5-26, story 154: an iOS check under a real `sandbox-exec`, on a temporary project with a temporary `HOME`. The check
 * holds an `ios-simulator` resource whose entry names a DerivedData folder under the home, so its profile is the one
 * `Profiles.check` builds with what the iOS simulator provider, found through `ServiceLoader` as `loop run` finds it,
 * declares: the CoreSimulator services, SwiftPM's cache and that folder, made by Loop and pinned. A fake `xcrun`, like
 * the one of m4-27, answers `simctl` and plays `xcodebuild`: it writes the DerivedData folder and SwiftPM's cache, and a
 * write anywhere else, another workspace's DerivedData or a folder of the home, fails with a denial. The check calls it
 * by its path, since `sh -lc` puts the system folders, the real `xcrun` among them, first on the `PATH`. No simulator
 * boots. The `simctl` case alone runs the real `xcrun simctl list`, which reaches CoreSimulator, so it is excluded per
 * push by `LOOP_SEATBELT_EXCLUDE_SIMULATOR=1`, like the simulator case of [AgentProfileSeatbeltTest], and skips on a
 * machine with no Xcode. Skips with a reason off macOS and inside an outer sandbox, and fails instead when
 * `LOOP_SEATBELT_REQUIRED` is set, as in the macOS CI job. No case calls `security` or a keychain.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Execution(ExecutionMode.CONCURRENT)
@ExtendWith(FailuresOnConsole::class)
class IosCheckSeatbeltTest {
    private lateinit var root: Path
    private lateinit var home: Path
    private lateinit var workspace: Path
    private lateinit var derivedData: Path
    private lateinit var swiftpmCache: Path
    private lateinit var otherDerivedData: Path
    private lateinit var documents: Path
    private lateinit var xcrun: Path
    private lateinit var runner: CoreCheckRunner
    private lateinit var env: Map<String, String>
    private lateinit var logHold: RealSeatbelt.LogHold
    private val udid =
        "FAKE0000-0000-0000-0000-" +
            UUID
                .randomUUID()
                .toString()
                .takeLast(12)
                .uppercase()

    @BeforeAll
    fun setUp() {
        RealSeatbelt.require()
        logHold = RealSeatbelt.holdLog(IosCheckSeatbeltTest::class.java)
        // Outside the user temporary folder, where every profile denies Loop's entries, and never named `loop`.
        root = Files.createTempDirectory(Path.of("/private/tmp"), "ios-check-probe-").toRealPath()
        home = root.resolve("home").createDirectories()
        val loopHome = home.resolve(".loop").createDirectories()
        home.resolve("Library/Preferences").createDirectories()
        val workspaceRoot = root.resolve("workspaces").createDirectories()
        workspace = workspaceRoot.resolve("Probe-1").createDirectories()
        derivedData = home.resolve("Library/Developer/Xcode/DerivedData/Probe-1")
        swiftpmCache = home.resolve("Library/Caches/org.swift.swiftpm")
        otherDerivedData = home.resolve("Library/Developer/Xcode/DerivedData/Probe-2").createDirectories()
        documents = home.resolve("Documents").createDirectories()

        // The fake xcrun sits outside the workspace, as the real one does, and keeps its calls in the check's workspace.
        val bin = root.resolve("bin").createDirectories()
        xcrun = bin.resolve("xcrun")
        xcrun.apply {
            writeText(FAKE_XCRUN)
            setPosixFilePermissions(PosixFilePermissions.fromString("rwxr-xr-x"))
        }

        val path = "/usr/bin:/bin:/usr/sbin:/sbin"
        val hostEnv = mapOf("HOME" to home.toString(), "PATH" to path)
        val host = hostPaths(hostEnv, home, home.resolve("Library/Keychains/loop.keychain-db")).getOrThrow()
        val sandbox = ServiceLoader.load(SandboxProvider::class.java).first { it.kind == "seatbelt" }.create()
        val simulator =
            ResourceDeclaration(
                kind = IOS_SIMULATOR,
                id = "iphone-16",
                provider = mapOf("device_type" to "iPhone 16", "derived_data_path" to "~/Library/Developer/Xcode/DerivedData/Probe-1"),
            )
        val plugins = ResourcePlugins.classpath
        val checks =
            CheckSandbox(
                sandbox = sandbox,
                config = SandboxConfig(kind = "seatbelt"),
                deny = DenyList(),
                loopHome = loopHome,
                workspaceRoot = workspaceRoot,
                host = host,
                tempRoot = root.resolve("tmp"),
                // As `checkSandboxFor` builds it for `loop run`: the providers of the classpath, the iOS one among them.
                resources = CheckResources(listOf(simulator)) { kind -> plugins.provider(kind) },
            )
        runner = CoreCheckRunner(sandbox = Result.success(checks))
        val user = System.getProperty("user.name")
        env =
            hostEnv +
            mapOf(
                "USER" to user,
                "LOGNAME" to user,
                "LANG" to "en_US.UTF-8",
                "LOOP_RESOURCE_UDID" to udid,
            )
    }

    @AfterAll
    fun tearDown() {
        val failures = mutableListOf<Throwable>()
        runCatching { if (::root.isInitialized) root.toFile().deleteRecursively() }.onFailure { failures.add(it) }
        runCatching { if (::logHold.isInitialized) logHold.release() }.onFailure { failures.add(it) }
        failures.firstOrNull()?.let { first ->
            failures.drop(1).forEach(first::addSuppressed)
            throw first
        }
    }

    @Test
    fun `an iOS check builds into its DerivedData path, writes SwiftPM's cache and drives the simulator through simctl`() {
        val run =
            check(
                "'$xcrun' simctl list devices -j > devices.json && " +
                    "'$xcrun' xcodebuild -scheme Probe -destination id=\$LOOP_RESOURCE_UDID -derivedDataPath '$derivedData' " +
                    "-IDEPackageSupportDisableManifestSandbox=YES -IDEPackageSupportDisablePluginExecutionSandbox=YES build test && " +
                    "'$xcrun' simctl install \$LOOP_RESOURCE_UDID '$derivedData/Build/Products/Debug-iphonesimulator/Probe.app' && " +
                    "'$xcrun' simctl launch \$LOOP_RESOURCE_UDID dev.loop.Probe && " +
                    "'$xcrun' simctl io \$LOOP_RESOURCE_UDID screenshot '$derivedData/Logs/Test/screen.png'",
            )

        run.assertPassed()
        assertTrue(udid in workspace.resolve("devices.json").readText(), run.describe())
        assertEquals("Probe\n", derivedData.resolve("Build/Products/Debug-iphonesimulator/Probe.app/Info.plist").readText())
        assertTrue(derivedData.resolve("Logs/Test/screen.png").exists(), "simctl wrote no screenshot in the DerivedData path")
        assertTrue(swiftpmCache.resolve("manifests/Probe.json").exists(), "xcodebuild wrote no manifest in SwiftPM's cache")
        assertEquals(
            listOf("simctl list", "xcodebuild", "simctl install", "simctl launch", "simctl io"),
            run.state
                .resolve("calls")
                .readLines()
                .map { it.split('\t').take(if (it.startsWith("simctl")) 2 else 1).joinToString(" ") },
        )
    }

    @Test
    fun `an iOS check that writes another workspace's DerivedData folder or a folder of the home fails`() {
        val run =
            check(
                "'$xcrun' xcodebuild -scheme Probe -derivedDataPath '$otherDerivedData' build; " +
                    "echo planted > '$documents/planted.txt'",
            )

        run.assertDenied(
            "the writes outside the listed paths",
            // Its stat already: the profile reads no DerivedData folder but the granted one, where Xcode kept tokens.
            { it.operation.startsWith("file-") && it.target.startsWith(otherDerivedData.toString()) },
            { it.operation.startsWith("file-write") && it.target.startsWith(documents.toString()) },
        )
        assertFalse(otherDerivedData.resolve("Build").exists(), "the check built into another workspace's DerivedData folder")
        assertFalse(documents.resolve("planted.txt").exists(), "the check wrote a folder of the home")
    }

    @Test
    @DisabledIfEnvironmentVariable(
        named = EXCLUDE_SIMULATOR,
        matches = "1",
        disabledReason = "the real simctl reaches CoreSimulator, so it runs in the seatbelt-simulator workflow instead of per push",
    )
    fun `simctl of the real Xcode lists the simulators under the iOS check profile, and is denied CoreSimulator without the resource`() {
        val simctl = ProcessBuilder("/usr/bin/xcrun", "--find", "simctl").redirectErrorStream(true).start()
        assumeTrue(simctl.waitFor(30, TimeUnit.SECONDS) && simctl.exitValue() == 0, "no Xcode with simctl on this machine")

        val held = check("xcrun simctl list devices -j > real-devices.json")
        val plain = check("xcrun simctl list devices -j", resource = null)

        held.assertPassed()
        assertTrue("\"devices\"" in workspace.resolve("real-devices.json").readText(), held.describe())
        plain.assertDenied(
            "simctl in a check holding no resource",
            { it.operation == "mach-lookup" && it.target.startsWith("com.apple.CoreSimulator.CoreSimulatorService") },
        )
    }

    /** What one check run did. */
    private data class Run(
        val result: CheckResult,
        val state: Path,
        val again: (() -> Run)?,
    ) {
        val denials: List<SandboxDenial> get() = result.sandbox?.denials.orEmpty()

        fun describe(): String =
            "exit ${result.exitCode}, could not run: ${result.couldNotRun}, output: ${result.output.take(MAX_SHOWN)}, " +
                "denials: ${denials.distinct().take(MAX_DENIALS_SHOWN).joinToString("; ") { "${it.operation} ${it.target}" }}, " +
                "gap: ${result.sandbox?.gap}"

        /**
         * The check failed and Seatbelt denied it, for each of [expected], at least one operation it accepts. The denials
         * are best effort (m5-38): a check that failed without an expected denial runs again, at most [DENIAL_RETRIES]
         * more times.
         */
        fun assertDenied(
            what: String,
            vararg expected: (SandboxDenial) -> Boolean,
        ) {
            var run = this
            repeat(DENIAL_RETRIES) {
                val rerun = run.again
                if (run.result.passed || run.deniedAll(*expected) || rerun == null) return@repeat
                println("check: an expected denial is missing, the check runs again\n  ${run.describe()}")
                run = rerun()
            }
            assertTrue(run.result.couldNotRun == null, "$what could not run: ${run.describe()}")
            assertFalse(run.result.passed, "$what passed: ${run.describe()}")
            assertTrue(run.deniedAll(*expected), "$what failed without an expected denial: ${run.describe()}")
        }

        private fun deniedAll(vararg expected: (SandboxDenial) -> Boolean) = expected.all { denials.any(it) }

        fun assertPassed() = assertTrue(result.passed, describe())
    }

    /** Runs [script] as a command check holding a [resource] of that kind in the workspace, through the core check runner. */
    private fun check(
        script: String,
        resource: String? = IOS_SIMULATOR,
    ): Run {
        // The fake xcrun's own record of this check, since the cases run at once in one workspace.
        val state = workspace.resolve(".xcrun-" + UUID.randomUUID())
        val command = CheckConfig.Command(script, timeoutMs = TIMEOUT_MS, resource = resource)
        val result = runBlocking { runner.run(command, workspace, env + ("FAKE_XCRUN_STATE" to state.toString())) }
        val run = Run(result, state) { check(script, resource) }
        // The report keeps what each check did, for a CI run's record.
        println("check: $script, holding ${resource ?: "no resource"}\n  ran ${result.durationMs} ms\n  ${run.describe()}")
        return run
    }

    private companion object {
        const val IOS_SIMULATOR = "ios-simulator"

        /** Set to 1 by the per push CI job, as for [AgentProfileSeatbeltTest]'s simulator case. */
        const val EXCLUDE_SIMULATOR = "LOOP_SEATBELT_EXCLUDE_SIMULATOR"
        const val TIMEOUT_MS = 60_000L
        const val MAX_SHOWN = 2_000
        const val MAX_DENIALS_SHOWN = 40

        /** How many more times a check whose expected denial is missing runs again, see `Run.assertDenied`. */
        const val DENIAL_RETRIES = 2

        /**
         * A fake `xcrun`, like the one of m4-27 (`plugins/resource-ios/src/test/resources/fake-xcrun/xcrun`): it records
         * each call, its arguments separated by tabs, in `$FAKE_XCRUN_STATE/calls`, answers `simctl` for the simulator of
         * `$LOOP_RESOURCE_UDID`, and plays `xcodebuild`, writing an app under its `-derivedDataPath` and a manifest in
         * SwiftPM's cache, as the real one does whatever its flags.
         */
        val FAKE_XCRUN =
            """
            #!/bin/bash
            set -eu
            state="${'$'}{FAKE_XCRUN_STATE:?FAKE_XCRUN_STATE is not set}"
            mkdir -p "${'$'}state"
            (IFS=${'$'}'\t'; printf '%s\n' "${'$'}*") >> "${'$'}state/calls"
            tool="${'$'}1"; shift
            case "${'$'}tool" in
            simctl)
                command="${'$'}1"; shift
                case "${'$'}command" in
                list) printf '{"devices":{"iOS-18-2":[{"udid":"%s","name":"loop-sim-iphone-16","state":"Booted"}]}}\n' "${'$'}LOOP_RESOURCE_UDID" ;;
                install) [ "${'$'}1" = "${'$'}LOOP_RESOURCE_UDID" ] && [ -f "${'$'}2/Info.plist" ] ;;
                launch) [ "${'$'}1" = "${'$'}LOOP_RESOURCE_UDID" ] && echo "${'$'}2: 4242" ;;
                io) [ "${'$'}1" = "${'$'}LOOP_RESOURCE_UDID" ] && mkdir -p "${'$'}(dirname "${'$'}3")" && printf 'PNG' > "${'$'}3" ;;
                *) echo "simctl: unknown subcommand ${'$'}command" >&2; exit 64 ;;
                esac
                ;;
            xcodebuild)
                derived=""
                while [ ${'$'}# -gt 0 ]; do
                    if [ "${'$'}1" = "-derivedDataPath" ]; then derived="${'$'}2"; shift; fi
                    shift
                done
                [ -n "${'$'}derived" ] || { echo "xcodebuild: no -derivedDataPath" >&2; exit 65; }
                mkdir -p "${'$'}HOME/Library/Caches/org.swift.swiftpm/manifests"
                echo '{}' > "${'$'}HOME/Library/Caches/org.swift.swiftpm/manifests/Probe.json"
                app="${'$'}derived/Build/Products/Debug-iphonesimulator/Probe.app"
                mkdir -p "${'$'}app"
                echo Probe > "${'$'}app/Info.plist"
                ;;
            *) echo "xcrun: error: unable to find utility ${'$'}tool" >&2; exit 72 ;;
            esac
            """.trimIndent() + "\n"
    }
}
