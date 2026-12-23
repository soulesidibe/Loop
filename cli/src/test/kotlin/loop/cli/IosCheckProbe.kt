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
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.ServiceLoader
import java.util.UUID
import kotlin.io.path.createDirectories
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * m5-26, story 154: the iOS checks of [IosCheckSeatbeltTest] and [IosCheckSimctlTest] under a real `sandbox-exec`, on a
 * temporary project with a temporary `HOME`. A check holds an `ios-simulator` resource whose entry names a DerivedData
 * folder under the home, so its profile is the one `Profiles.check` builds with what the iOS simulator provider, found
 * through `ServiceLoader` as `loop run` finds it, declares: the CoreSimulator services, SwiftPM's cache and that folder,
 * made by Loop and pinned. A fake `xcrun` ([xcrun]), like the one of m4-27, answers `simctl` and plays `xcodebuild`. No
 * simulator boots. [start] skips with a reason off macOS and inside an outer sandbox, and fails instead when
 * `LOOP_SEATBELT_REQUIRED` is set, as in the macOS CI jobs. It holds the unified log for its [owner] class until
 * [close]. No check calls `security` or a keychain.
 */
internal class IosCheckProbe private constructor(
    owner: Class<*>,
) : AutoCloseable {
    private val logHold: RealSeatbelt.LogHold = RealSeatbelt.holdLog(owner)

    // Outside the user temporary folder, where every profile denies Loop's entries, and never named `loop`.
    private val root: Path = Files.createTempDirectory(Path.of("/private/tmp"), "ios-check-probe-").toRealPath()
    private val home: Path = root.resolve("home").createDirectories()
    private val workspaceRoot: Path = root.resolve("workspaces").createDirectories()
    val workspace: Path = workspaceRoot.resolve("Probe-1").createDirectories()

    /** The DerivedData folder the simulator entry names, which Loop makes and the check writes. */
    val derivedData: Path = home.resolve("Library/Developer/Xcode/DerivedData/Probe-1")
    val swiftpmCache: Path = home.resolve("Library/Caches/org.swift.swiftpm")

    /** Another workspace's DerivedData folder, which no check of this one writes or reads. */
    val otherDerivedData: Path = home.resolve("Library/Developer/Xcode/DerivedData/Probe-2").createDirectories()
    val documents: Path = home.resolve("Documents").createDirectories()

    /** The fake `xcrun`, outside the workspace as the real one is, called by its path since its folder is not on the `PATH`. */
    val xcrun: Path = root.resolve("bin").createDirectories().resolve("xcrun")

    /** The UDID the fake `xcrun` answers for, the check's `LOOP_RESOURCE_UDID`. */
    val udid: String =
        "FAKE0000-0000-0000-0000-" +
            UUID
                .randomUUID()
                .toString()
                .takeLast(12)
                .uppercase()

    private val runner: CoreCheckRunner
    private val env: Map<String, String>

    init {
        home.resolve(".loop").createDirectories()
        home.resolve("Library/Preferences").createDirectories()
        xcrun.apply {
            writeText(FAKE_XCRUN)
            setPosixFilePermissions(PosixFilePermissions.fromString("rwxr-xr-x"))
        }
        val hostEnv = mapOf("HOME" to home.toString(), "PATH" to "/usr/bin:/bin:/usr/sbin:/sbin")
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
                loopHome = home.resolve(".loop"),
                workspaceRoot = workspaceRoot,
                host = host,
                tempRoot = root.resolve("tmp"),
                // As `checkSandboxFor` builds it for `loop run`: the providers of the classpath, the iOS one among them.
                resources = CheckResources(listOf(simulator)) { kind -> plugins.provider(kind) },
            )
        runner = CoreCheckRunner(sandbox = Result.success(checks))
        val user = System.getProperty("user.name")
        env = hostEnv + mapOf("USER" to user, "LOGNAME" to user, "LANG" to "en_US.UTF-8", "LOOP_RESOURCE_UDID" to udid)
    }

    /** Runs [script] as a command check holding a [resource] of that kind in the workspace, through the core check runner. */
    fun check(
        script: String,
        resource: String? = IOS_SIMULATOR,
    ): IosCheckRun {
        // The fake xcrun's own record of this check, since the cases run at once in one workspace.
        val state = workspace.resolve(".xcrun-" + UUID.randomUUID())
        val command = CheckConfig.Command(script, timeoutMs = TIMEOUT_MS, resource = resource)
        val result = runBlocking { runner.run(command, workspace, env + ("FAKE_XCRUN_STATE" to state.toString())) }
        val run = IosCheckRun(result, state) { check(script, resource) }
        // The report keeps what each check did, for a CI run's record.
        println("check: $script, holding ${resource ?: "no resource"}\n  ran ${result.durationMs} ms\n  ${run.describe()}")
        return run
    }

    override fun close() {
        val failures = mutableListOf<Throwable>()
        runCatching { root.toFile().deleteRecursively() }.onFailure { failures.add(it) }
        runCatching { logHold.release() }.onFailure { failures.add(it) }
        failures.firstOrNull()?.let { first ->
            failures.drop(1).forEach(first::addSuppressed)
            throw first
        }
    }

    companion object {
        const val IOS_SIMULATOR = "ios-simulator"
        const val TIMEOUT_MS = 60_000L

        /** A probe for the test class [owner], or a skip off macOS and inside an outer sandbox. */
        fun start(owner: Class<*>): IosCheckProbe {
            RealSeatbelt.require()
            return IosCheckProbe(owner)
        }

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

/** What one check run of [IosCheckProbe] did. */
internal data class IosCheckRun(
    val result: CheckResult,
    val state: Path,
    val again: (() -> IosCheckRun)?,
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

    private companion object {
        const val MAX_SHOWN = 2_000
        const val MAX_DENIALS_SHOWN = 40

        /** How many more times a check whose expected denial is missing runs again, see [assertDenied]. */
        const val DENIAL_RETRIES = 2
    }
}
