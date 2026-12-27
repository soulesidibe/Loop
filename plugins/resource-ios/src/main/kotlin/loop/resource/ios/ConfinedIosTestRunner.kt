package loop.resource.ios

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import loop.api.ResourceException
import loop.api.RunnerEvent.Output.Stream
import loop.runner.process.LaunchSpec
import loop.runner.process.ProcessEvent
import loop.runner.process.ProcessGroupLauncher
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteRecursively
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.walk
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** Specification for one `ios_ui_test` run (unit tests, UI tests, or the full scheme). */
public data class IosTestSpec(
    val project: String? = null,
    val workspace: String? = null,
    val scheme: String,
    /** The test plan of [scheme] to run, null for its default one. */
    val testPlan: String? = null,
    val sandboxed: Boolean = true,
    val deviceType: String? = null,
    val runtime: String? = null,
    val onlyTesting: List<String> = emptyList(),
    val allowLocalhost: Boolean = false,
    val timeoutMs: Long = 3_600_000L,
)

/** Outcome of Step 1 (`xcodebuild build-for-testing` inside Loop's closed Seatbelt check sandbox). */
public data class IosBuildOutcome(
    val exitCode: Int?,
    val output: String,
    val timedOut: Boolean = false,
    val startError: String? = null,
)

/** Outcome of the complete `ios_ui_test` pipeline. */
public data class IosTestOutcome(
    val exitCode: Int?,
    val output: String,
    val durationMs: Long,
    val timedOut: Boolean = false,
    val startError: String? = null,
)

/** Executes `xcodebuild build-for-testing` inside Loop's closed Seatbelt check profile. */
public fun interface ClosedBuildExecutor {
    public suspend fun run(
        argv: List<String>,
        cwd: Path,
        env: Map<String, String>,
        timeoutMs: Long,
    ): IosBuildOutcome
}

/**
 * Unified sandboxed iOS test runner for Loop (`type: ios_ui_test`):
 *
 * 1. Builds inside Loop's closed Seatbelt check profile (`xcodebuild build-for-testing` with `-Xfrontend -disable-sandbox`,
 *    `-scmProvider system`, `ENABLE_DEBUG_DYLIB=NO`, `OTHER_LDFLAGS='$(inherited) -Wl,-headerpad,0x400'`, and Xcode
 *    package sandbox disable flags). Never exposes `CoreSimulatorService` or `simctl` to the build or agent.
 * 2. When `sandboxed = true`, stages `.app` bundles into a Loop-owned host folder, audits bundle symlinks, thins
 *    universal Mach-Os to the host arch, compiles per-UDID Seatbelt profiles (`app_confined.sb` + `sim_device.sb`),
 *    injects `LC_LOAD_DYLIB @rpath/s.dylib` into every non-system Mach-O (failing closed on `__interpose`, external
 *    dylibs, unsafe `LC_RPATH`, or missing header pad), ad-hoc re-signs inside-out, and sanitizes `.xctestrun`.
 * 3. Boots a fresh ephemeral simulator (confined via Layer 2 `launchd_sim` when `sandboxed = true`), runs only
 *    `xcodebuild test-without-building`, ends the run if that `launchd_sim` ends, and always shuts down and deletes the ephemeral simulator and staging folder.
 */
public class ConfinedIosTestRunner(
    private val hostHome: Path,
    private val hostEnv: Map<String, String> = System.getenv(),
    private val cacheDir: Path = hostHome.resolve(".loop-tools/simbox"),
    private val stageRoot: Path = Path.of("/private/tmp"),
    private val hostArch: String = SimboxBuilder.detectHostArch(),
    private val launcher: ProcessGroupLauncher = ProcessGroupLauncher(),
    /** The running `launchd_sim` processes of a simulator, by its UDID; a seam for tests. */
    private val launchdSims: (String) -> List<ProcessHandle> = LaunchdSim::running,
    /** The longest try to delete a simulator that stopped during the tests; a seam for tests. */
    private val deleteTimeout: Duration = 10.seconds,
    /** The `sandbox-exec` that confines the copy of the products of a build; a seam for tests. */
    private val sandboxExec: Path = BuildProducts.SANDBOX_EXEC,
    /** Loop's own files and folders, which no process of a sandboxed simulator reads, wherever they are. */
    private val hidden: List<Path> = emptyList(),
) {
    /** Runs the full pipeline for [spec] in [workspace], using [closedBuild] for Step 1. The output names a staging folder left behind. */
    public suspend fun run(
        spec: IosTestSpec,
        workspace: Path,
        buildEnv: Map<String, String>,
        closedBuild: ClosedBuildExecutor,
    ): IosTestOutcome {
        var left: Path? = null
        val outcome = runPipeline(spec, workspace, buildEnv, closedBuild) { left = it }
        val stage = left ?: return outcome
        return outcome.copy(output = "${outcome.output}\nLoop could not delete its folder $stage".trimStart())
    }

    /** The pipeline of [run]; [onStageLeft] gets the staging folder when its delete failed. */
    @OptIn(ExperimentalPathApi::class)
    private suspend fun runPipeline(
        spec: IosTestSpec,
        workspace: Path,
        buildEnv: Map<String, String>,
        closedBuild: ClosedBuildExecutor,
        onStageLeft: (Path) -> Unit,
    ): IosTestOutcome {
        val started = TimeSource.Monotonic.markNow()
        val remainingMs = { (spec.timeoutMs - started.elapsedNow().inWholeMilliseconds).coerceAtLeast(1_000L) }
        val derivedData = workspace.resolve(".build/DerivedData")
        val buildArgv = buildForTestingArgs(spec, derivedData, hostArch)

        // An .xctestrun of an earlier build must never stand for this one's.
        val productsRoot = realFolder(workspace).resolve(workspace.relativize(derivedData)).resolve("Build/Products")
        val products = BuildProducts(productsRoot, sandboxExec) { remainingMs().milliseconds }
        try {
            if (insideWorkspace(productsRoot, workspace)) {
                runInterruptible(Dispatchers.IO) { products.delete(findXctestruns(productsRoot)) }
            }
        } catch (e: IOException) {
            return IosTestOutcome(
                null,
                "",
                started.elapsedNow().inWholeMilliseconds,
                startError = "cannot remove the .xctestrun of an earlier build: ${e.message}",
            )
        }

        // Step 1: Closed build inside Loop's Seatbelt check profile.
        val build = closedBuild.run(buildArgv, workspace, buildEnv, remainingMs())
        if (build.startError != null) {
            return IosTestOutcome(null, "", started.elapsedNow().inWholeMilliseconds, startError = build.startError)
        }
        if (build.timedOut) {
            return IosTestOutcome(
                null,
                IosTestOutput.summarize(build.output, null),
                started.elapsedNow().inWholeMilliseconds,
                timedOut = true,
            )
        }
        // `xcodebuild` exits so before it builds anything, so no agent code wrote this line, and it says nothing of the change.
        if (spec.testPlan != null && build.exitCode == USAGE_EXIT && NO_SUCH_PLAN in build.output) {
            return IosTestOutcome(
                null,
                IosTestOutput.summarize(build.output, build.exitCode),
                started.elapsedNow().inWholeMilliseconds,
                startError = "the scheme ${spec.scheme} has no test plan named ${spec.testPlan}: correct test_plan",
            )
        }
        if (build.exitCode != 0) {
            return IosTestOutcome(
                build.exitCode,
                IosTestOutput.summarize(build.output, build.exitCode),
                started.elapsedNow().inWholeMilliseconds,
            )
        }

        // Step 2: Locate built products and .xctestrun.
        if (!insideWorkspace(productsRoot, workspace)) {
            return IosTestOutcome(
                null,
                "",
                started.elapsedNow().inWholeMilliseconds,
                startError = "xcodebuild build-for-testing left no products folder inside the workspace at $productsRoot",
            )
        }
        val built =
            try {
                findXctestruns(productsRoot)
            } catch (e: IOException) {
                return IosTestOutcome(null, "", started.elapsedNow().inWholeMilliseconds, startError = "$CANNOT_CHOOSE: $e")
            }
        if (built.isEmpty()) {
            return IosTestOutcome(
                null,
                "",
                started.elapsedNow().inWholeMilliseconds,
                startError = "$CANNOT_CHOOSE: xcodebuild build-for-testing produced no .xctestrun under $productsRoot",
            )
        }

        // Step 3: Create ephemeral simulator and stage/confine bundles.
        var udid: String? = null
        // Set right before the create: a create stopped halfway may leave a simulator whose UDID was never read.
        var created: String? = null
        val stageDir = Files.createTempDirectory(stageRoot.createDirectories(), STAGE_PREFIX).toRealPath()
        var terminals: HostTerminals? = null
        try {
            val (xctestrunSrc, configProductsDir) =
                try {
                    val expired = { started.elapsedNow().inWholeMilliseconds >= spec.timeoutMs }
                    runInterruptible(Dispatchers.IO) {
                        val chosen = chosenXctestrun(products, built, stageDir.resolve("xctestruns"), spec.testPlan, expired)
                        chosen to productsConfigDir(productsRoot, chosen)
                    }
                } catch (e: IOException) {
                    return IosTestOutcome(
                        null,
                        "",
                        started.elapsedNow().inWholeMilliseconds,
                        startError = "$CANNOT_CHOOSE: ${e.message ?: e}",
                    )
                }
            val xcrun = Xcrun(hostEnv, launcher, stageDir)
            if (!xcrun.available()) {
                return IosTestOutcome(
                    null,
                    "",
                    started.elapsedNow().inWholeMilliseconds,
                    startError = "xcrun is not available on PATH",
                )
            }
            val (deviceType, resolvedRuntime) =
                if (spec.deviceType != null) {
                    spec.deviceType to spec.runtime
                } else {
                    selectDefaultSimulator(xcrun, spec.runtime)
                        ?: return IosTestOutcome(
                            null,
                            "",
                            started.elapsedNow().inWholeMilliseconds,
                            startError = "no available iPhone simulator runtime and device type found via xcrun simctl",
                        )
                }
            val simName = "$EPHEMERAL_PREFIX${ProcessHandle.current().pid()}-${UUID.randomUUID().toString().take(8)}"
            val createArgs = listOfNotNull("simctl", "create", simName, deviceType, resolvedRuntime)
            created = simName
            udid =
                runInterruptible(Dispatchers.IO) {
                    xcrun
                        .run(createArgs, 60.seconds)
                        .lines()
                        .lastOrNull { it.isNotBlank() }
                        ?.trim()
                } ?: return IosTestOutcome(
                    null,
                    "",
                    started.elapsedNow().inWholeMilliseconds,
                    startError = "xcrun simctl create printed no simulator UDID",
                )

            val stagedProducts = stageDir.resolve(configProductsDir.name).createDirectories()
            val stagedXctestrun = stageDir.resolve("run.xctestrun")
            val launchdDylib: Path?

            if (spec.sandboxed) {
                val open = HostTerminals.open().also { terminals = it }
                launchdDylib =
                    runInterruptible(Dispatchers.IO) {
                        stageAndConfine(
                            udid = udid,
                            products = products,
                            productsSrc = configProductsDir,
                            xctestrunSrc = xctestrunSrc,
                            stageDir = stageDir,
                            stagedProducts = stagedProducts,
                            stagedXctestrun = stagedXctestrun,
                            allowLocalhost = spec.allowLocalhost,
                            terminals = open.listed,
                        )
                    }
            } else {
                launchdDylib = null
                runInterruptible(Dispatchers.IO) {
                    stageUnconfined(
                        products = products,
                        productsSrc = configProductsDir,
                        xctestrunSrc = xctestrunSrc,
                        stagedProducts = stagedProducts,
                        stagedXctestrun = stagedXctestrun,
                    )
                }
            }

            // Boot ephemeral simulator (with Layer 2 launchd_sim confinement when sandboxed).
            val bootEnv =
                if (launchdDylib != null) {
                    hostEnv + ("SIMCTL_CHILD_DYLD_INSERT_LIBRARIES" to launchdDylib.toAbsolutePath().toString())
                } else {
                    hostEnv
                }

            // Step 4: Run only xcodebuild test-without-building against the staged xctestrun.
            val testArgv = testWithoutBuildingArgs(stagedXctestrun, udid, stageDir, spec.onlyTesting)
            val testResult = bootAndTest(udid, Xcrun(bootEnv, launcher, stageDir), spec.sandboxed, testArgv, stageDir, remainingMs)
            val sanitizedOutput =
                IosTestOutput
                    .summarize(withoutResultBundle(testResult.output, stageDir), testResult.exitCode)
                    .replace(stageDir.toString(), "<staged>")
            val unproven =
                if (testResult.exitCode == 0 && testResult.startError == null) {
                    noTestReason(Xcrun(hostEnv, launcher, stageDir), stageDir.resolve(RESULT_BUNDLE), spec.testPlan)
                } else {
                    null
                }
            return IosTestOutcome(
                exitCode = testResult.exitCode,
                output = sanitizedOutput,
                durationMs = started.elapsedNow().inWholeMilliseconds,
                timedOut = testResult.timedOut,
                startError = testResult.startError ?: unproven?.replace(stageDir.toString(), "<staged>"),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return IosTestOutcome(
                exitCode = null,
                output = "",
                durationMs = started.elapsedNow().inWholeMilliseconds,
                startError = "ios_ui_test failed: ${e.message ?: e::class.simpleName}",
            )
        } finally {
            // Always clean up the ephemeral simulator and staging folder, even on cancellation or timeout.
            withContext(kotlinx.coroutines.NonCancellable) {
                (udid ?: created)?.let { id ->
                    runCatching {
                        val cleanup = Xcrun(hostEnv, launcher, stageRoot)
                        runCatching { cleanup.run(listOf("simctl", "shutdown", id), 30.seconds) }
                        runCatching { cleanup.run(listOf("simctl", "delete", id), 30.seconds) }
                    }
                }
                runCatching { terminals?.close() }
                // A copy that failed halfway leaves the modes of the build, such as a folder that Loop could not empty.
                runCatching { HostCommand.run(listOf("/bin/chmod", "-R", "u+rwX", "$stageDir")) }
                runCatching { stageDir.deleteRecursively() }.onFailure { onStageLeft(stageDir) }
            }
        }
    }

    /**
     * Boots the simulator [udid] with [xcrun], then runs [testArgv] on it. Only this boot loads Loop's profile, and
     * `xcodebuild` boots a simulator that stopped again: when [confined], the run ends with the `launchd_sim` of this boot,
     * and the simulator is deleted at once. The outcome then has no exit code, for one of 0 would pass the check.
     */
    internal suspend fun bootAndTest(
        udid: String,
        xcrun: Xcrun,
        confined: Boolean,
        testArgv: List<String>,
        cwd: Path,
        remainingMs: () -> Long,
    ): IosBuildOutcome {
        val launchd =
            runInterruptible(Dispatchers.IO) {
                xcrun.run(listOf("simctl", "boot", udid), 120.seconds)
                val found = if (confined) launchdSims(udid) else emptyList()
                if (confined && found.size != 1) {
                    throw IOException("the booted simulator has ${found.size} launchd_sim processes, Loop watches exactly one")
                }
                xcrun.run(listOf("simctl", "bootstatus", udid, "-b"), 180.seconds)
                found.singleOrNull()
            } ?: return runHostProcess(testArgv, cwd, hostEnv, remainingMs())

        val output = TestRunOutput()
        var deleted = true
        val result =
            whileAlive(launchd, onEnd = { deleted = runInterruptible(Dispatchers.IO) { deleteStopped(udid) } }) {
                runHostProcess(testArgv, cwd, hostEnv, remainingMs(), output)
            }
        if (result != null) return result
        val left = if (deleted) "" else ". Loop could not delete it: run `xcrun simctl delete $udid`"
        return IosBuildOutcome(null, output.toString(), startError = "the simulator stopped before the end of the tests$left")
    }

    /** Why a run that `xcodebuild` ended with 0 proves nothing by its result [bundle], null when a test ran. */
    private suspend fun noTestReason(
        xcrun: Xcrun,
        bundle: Path,
        testPlan: String?,
    ): String? =
        try {
            runInterruptible(Dispatchers.IO) { TestCounts.read(xcrun, bundle) }.noTestReason(testPlan)
        } catch (e: IOException) {
            "cannot read which tests ran: ${e.message}"
        } catch (e: ResourceException) {
            "cannot read which tests ran: ${e.message}"
        }

    /** The result of [block], or null once [process] ended, even right at its end: [block] is then cancelled while [onEnd] runs. */
    private suspend fun <T : Any> whileAlive(
        process: ProcessHandle,
        onEnd: suspend () -> Unit,
        block: suspend () -> T,
    ): T? =
        coroutineScope {
            if (!process.isAlive) {
                onEnd()
                return@coroutineScope null
            }
            val work = async { block() }
            val watcher =
                launch {
                    while (process.isAlive) delay(WATCH_INTERVAL)
                    work.cancel()
                    onEnd()
                }
            work.join()
            if (process.isAlive) {
                watcher.cancel()
                work.await()
            } else {
                watcher.join()
                null
            }
        }

    /**
     * Deletes the simulator [udid], whose confined `launchd_sim` ended, and ends the `launchd_sim` of any later boot.
     * Tries again until [deleteTimeout] passed, for a boot may be on its way; false when something of the simulator may
     * be left.
     */
    private fun deleteStopped(udid: String): Boolean {
        val xcrun = Xcrun(hostEnv, launcher, stageRoot)
        val started = TimeSource.Monotonic.markNow()
        val left = { deleteTimeout - started.elapsedNow() }
        while (left().isPositive()) {
            attempt { launchdSims(udid).forEach { it.destroyForcibly() } }
            // The simulator is shut down by now, unless it boots again: only then does the delete need a shutdown first.
            attempt { xcrun.run(listOf("simctl", "delete", udid), left()) }
                ?: attempt { xcrun.run(listOf("simctl", "shutdown", udid), left()) }
            if (attempt { xcrun.devices(left()).none { it.udid == udid } && launchdSims(udid).isEmpty() } == true) return true
            Thread.sleep(WATCH_INTERVAL.inWholeMilliseconds)
        }
        return false
    }

    /** The result of [block], null when it failed. An interrupt goes through: the run was cancelled. */
    private fun <T : Any> attempt(block: () -> T): T? =
        try {
            block()
        } catch (e: InterruptedException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

    private fun stageAndConfine(
        udid: String,
        products: BuildProducts,
        productsSrc: Path,
        xctestrunSrc: Path,
        stageDir: Path,
        stagedProducts: Path,
        stagedXctestrun: Path,
        allowLocalhost: Boolean,
        terminals: List<Path>,
    ): Path {
        copyAppBundles(products, productsSrc, stagedProducts, stripPreviewDylib = true)
        auditLinks(stagedProducts)
        MachO.auditNameUnused(stagedProducts, SIMBOX_FILE).getOrThrow()
        thinUniversalMachOs(stagedProducts)

        val simbox = SimboxBuilder(cacheDir, hostEnv, hostArch)
        val deviceDir = hostHome.resolve("Library/Developer/CoreSimulator/Devices").resolve(udid)
        val logsDir = hostHome.resolve("Library/Logs/CoreSimulator").resolve(udid)
        val artifacts =
            simbox.build(
                stageDir,
                SimboxBuilder.ProfileParams(
                    home = hostHome,
                    deviceDir = deviceDir,
                    logsDir = logsDir,
                    udid = udid,
                    allowLocalhost = allowLocalhost,
                    hidden = hidden,
                    terminals = terminals,
                ),
            )

        addSimbox(stagedProducts, artifacts.appDylib)
        auditAndInject(stagedProducts)

        // Ad-hoc re-sign inside-out.
        resignInsideOut(stagedProducts)

        // Write sanitized xctestrun.
        XctestrunSanitizer.sanitizeFile(xctestrunSrc, stagedXctestrun, stripUntrustedEnv = true).getOrThrow()
        return artifacts.launchdDylib
    }

    /** Audits the links of each bundle of [stagedProducts] on its own: installed on the simulator, it has no neighbour. */
    internal fun auditLinks(stagedProducts: Path) {
        stagedProducts.listDirectoryEntries().forEach { MachO.auditBundleSymlinks(it).getOrThrow() }
    }

    /** Copies [dylib], Loop's `s.dylib`, to each app of [stagedProducts], and to each test bundle there, which has no host app. */
    internal fun addSimbox(
        stagedProducts: Path,
        dylib: Path,
    ) {
        stagedProducts
            .listDirectoryEntries("*.{app,xctest}")
            .filter { it.isDirectory() && !Files.isSymbolicLink(it) }
            .forEach { bundle ->
                val frameworks = bundle.resolve("Frameworks").createDirectories()
                Files.copy(dylib, frameworks.resolve(SIMBOX_FILE), StandardCopyOption.REPLACE_EXISTING)
            }
    }

    /** Audits every Mach-O of [stagedProducts] and makes it load `s.dylib`, except Loop's own copies, the only ones of that name. */
    internal fun auditAndInject(stagedProducts: Path) {
        for (binary in findMachOs(stagedProducts).filter { it.name != SIMBOX_FILE }) {
            MachO.injectLoadDylib(binary, MachO.SIMBOX_INSTALL_NAME, stagedProducts.relativize(binary)).getOrThrow()
        }
    }

    private fun stageUnconfined(
        products: BuildProducts,
        productsSrc: Path,
        xctestrunSrc: Path,
        stagedProducts: Path,
        stagedXctestrun: Path,
    ) {
        copyAppBundles(products, productsSrc, stagedProducts, stripPreviewDylib = false)
        resignInsideOut(stagedProducts)
        XctestrunSanitizer.sanitizeFile(xctestrunSrc, stagedXctestrun, stripUntrustedEnv = false).getOrThrow()
    }

    private fun copyAppBundles(
        products: BuildProducts,
        productsSrc: Path,
        stagedProducts: Path,
        stripPreviewDylib: Boolean,
    ) {
        val bundles =
            productsSrc
                .listDirectoryEntries()
                .filter {
                    !Files.isSymbolicLink(it) &&
                        it.isDirectory() &&
                        (it.name.endsWith(".app") || it.name.endsWith(".xctest") || it.name.endsWith(".framework"))
                }
        if (bundles.isEmpty()) {
            throw IOException("no built .app, .xctest, or .framework bundles found in $productsSrc")
        }
        products.copy(bundles, stagedProducts)
        if (stripPreviewDylib) {
            stagedProducts
                .walk()
                .filter { it.name == "__preview.dylib" }
                .toList()
                .forEach { Files.delete(it) }
        }
    }

    private fun findMachOs(root: Path): List<Path> {
        val found = mutableListOf<Path>()
        Files.walkFileTree(
            root,
            object : SimpleFileVisitor<Path>() {
                override fun visitFile(
                    file: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult {
                    if (!attrs.isSymbolicLink && attrs.isRegularFile && MachO.isMachO(file)) {
                        found.add(file)
                    }
                    return FileVisitResult.CONTINUE
                }
            },
        )
        return found.sorted()
    }

    private fun thinUniversalMachOs(root: Path) {
        for (binary in findMachOs(root)) {
            if (!MachO.isUniversal(binary)) continue
            val tmp = binary.resolveSibling(".${binary.name}.$hostArch.tmp")
            try {
                runSimple(listOf("xcrun", "lipo", "-thin", hostArch, binary.toString(), "-output", tmp.toString()), root)
                runCatching { Files.setPosixFilePermissions(tmp, Files.getPosixFilePermissions(binary, LinkOption.NOFOLLOW_LINKS)) }
                Files.move(tmp, binary, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (e: Exception) {
                runCatching { Files.deleteIfExists(tmp) }
                throw e
            }
        }
    }

    private fun resignInsideOut(root: Path) {
        val nestedBundles = mutableListOf<Path>()
        val topApps = mutableListOf<Path>()
        Files.walkFileTree(
            root,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(
                    dir: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult {
                    if (dir == root || attrs.isSymbolicLink) return FileVisitResult.CONTINUE
                    val name = dir.name
                    when {
                        name.endsWith(".app") && dir.parent == root -> topApps.add(dir)
                        BUNDLE_SUFFIXES.any { name.endsWith(it) } -> nestedBundles.add(dir)
                    }
                    return FileVisitResult.CONTINUE
                }
            },
        )
        // The signature of a bundle covers its own executable only: a library or a helper beside it needs one of its own.
        val own = (nestedBundles + topApps).map(::executableOf).toSet()
        for (binary in findMachOs(root).filter { it !in own }.sortedByDescending { it.nameCount }) {
            runSimple(listOf("codesign", "-f", "-s", "-", binary.toString()), root)
        }
        for (bundle in nestedBundles.sortedByDescending { it.nameCount }) {
            runSimple(listOf("codesign", "-f", "-s", "-", bundle.toString()), root)
        }
        for (app in topApps.sorted()) {
            runSimple(listOf("codesign", "-f", "-s", "-", app.toString()), root)
        }
    }

    /** The executable that the signature of [bundle] covers, as its `Info.plist` names it. */
    private fun executableOf(bundle: Path): Path {
        val read = listOf("/usr/bin/plutil", "-extract", "CFBundleExecutable", "raw", "-o", "-", "--", "${bundle.resolve("Info.plist")}")
        val ended = HostCommand.run(read)
        return bundle.resolve(if (ended.exitCode == 0) ended.out.trim() else bundle.name.substringBeforeLast('.'))
    }

    private fun runSimple(
        argv: List<String>,
        cwd: Path,
    ) {
        val ended = HostCommand.run(argv, cwd, hostEnv)
        if (ended.exitCode != 0) throw IOException("${argv.joinToString(" ")} failed (exit ${ended.exitCode}): ${ended.reason}")
    }

    private suspend fun runHostProcess(
        argv: List<String>,
        cwd: Path,
        env: Map<String, String>,
        timeoutMs: Long,
        output: TestRunOutput = TestRunOutput(),
    ): IosBuildOutcome {
        var exitCode: Int? = null
        var spawnFailed: String? = null
        val finished =
            withTimeoutOrNull(timeoutMs.milliseconds) {
                launcher.launch(LaunchSpec(argv, cwd, env)).collect { event ->
                    when (event) {
                        is ProcessEvent.Line -> {
                            if (event.stream == Stream.Stdout || event.stream == Stream.Stderr) {
                                output.add(event.text)
                            }
                        }
                        is ProcessEvent.Exited -> exitCode = event.exitCode
                        is ProcessEvent.SpawnFailed -> spawnFailed = event.message
                        is ProcessEvent.Started, is ProcessEvent.Ended -> Unit
                    }
                }
            } != null
        return IosBuildOutcome(
            exitCode = if (finished) exitCode else null,
            output = output.toString(),
            timedOut = !finished,
            startError = spawnFailed,
        )
    }

    private fun selectDefaultSimulator(
        xcrun: Xcrun,
        requestedRuntime: String?,
    ): Pair<String, String?>? {
        val runtimesText = runCatching { xcrun.run(listOf("simctl", "list", "runtimes", "-j"), 30.seconds) }.getOrNull()
        if (runtimesText != null) {
            selectSimulatorFromRuntimesJson(runtimesText, requestedRuntime)?.let { return it }
        }
        val text = runCatching { xcrun.run(listOf("simctl", "list", "devicetypes", "-j"), 30.seconds) }.getOrNull() ?: return null
        val parsed = runCatching { JSON.decodeFromString<DeviceTypeList>(text) }.getOrNull() ?: return null
        val iphones = parsed.devicetypes.filter { it.name.startsWith("iPhone") }
        return iphones.lastOrNull()?.identifier?.let { it to requestedRuntime }
    }

    /** [output] without the lines that only say where the result bundle of [stageDir] is: it is deleted with the run. */
    private fun withoutResultBundle(
        output: String,
        stageDir: Path,
    ): String {
        // xcodebuild may print the path without its /private.
        val bundle = "/${stageDir.name}/$RESULT_BUNDLE"
        return output
            .lines()
            .filterNot { line ->
                val text = line.trim()
                text in RESULT_BUNDLE_HEADINGS || (text.startsWith("/") && text.endsWith(bundle))
            }.joinToString("\n")
    }

    /** [folder] with no link on its way, when it exists. */
    private fun realFolder(folder: Path): Path =
        try {
            folder.toRealPath()
        } catch (_: IOException) {
            folder
        }

    /** True when [folder] exists and no link on the way takes it out of [workspace], which agent code can write. */
    private fun insideWorkspace(
        folder: Path,
        workspace: Path,
    ): Boolean =
        try {
            folder.toRealPath() == folder && folder.startsWith(workspace.toRealPath())
        } catch (_: IOException) {
            false
        }

    private fun findXctestruns(productsRoot: Path): List<Path> =
        productsRoot
            .listDirectoryEntries("*.xctestrun")
            .filter { !Files.isSymbolicLink(it) && it.isRegularFile() }

    /**
     * The `.xctestrun` of the build to run, one of [sources], as a copy in [target] that agent code cannot change. Xcode writes
     * one for each test plan of the scheme, so the one of [testPlan], else of the default plan. Throws an [IOException]
     * that names the reason when several could be meant, since the tests of another plan prove nothing, or once the time
     * of the check is [expired].
     */
    private fun chosenXctestrun(
        products: BuildProducts,
        sources: List<Path>,
        target: Path,
        testPlan: String?,
        expired: () -> Boolean,
    ): Path {
        // Agent code writes this folder, and each file costs a process on the host.
        if (sources.size > MAX_XCTESTRUNS) throw IOException("the build has ${sources.size} .xctestrun files, more than $MAX_XCTESTRUNS")
        products.copy(sources, target)
        val files = findXctestruns(target)
        if (files.size != sources.size) throw IOException("the .xctestrun files changed during the check")
        if (testPlan == null && files.size == 1) return files.single()
        val plans =
            files.associateWith {
                if (expired()) throw IOException("the time of the check ran out")
                XctestrunSanitizer.testPlanOf(it)
            }
        val names =
            plans.values
                .mapNotNull { it?.name }
                .sorted()
                .map { name -> name.filterNot { it.isISOControl() }.take(MAX_PLAN_NAME) }
                .filter { it.isNotBlank() }
        val found = if (names.isEmpty()) "no test plan" else "the test plans ${names.joinToString(", ", limit = MAX_PLANS_NAMED)}"
        if (testPlan != null) {
            val named = plans.filterValues { it?.name == testPlan }.keys
            return when (named.size) {
                1 -> named.single()
                0 -> throw IOException("the build has $found, not one named $testPlan: correct test_plan")
                else -> throw IOException("the build has ${named.size} .xctestrun files of the test plan $testPlan")
            }
        }
        return plans.entries.singleOrNull { it.value?.isDefault == true }?.key
            ?: throw IOException("the build has ${files.size} .xctestrun files and $found, with no single default one: set test_plan")
    }

    /**
     * The folder of [productsRoot] with the products that the `.xctestrun` [chosen] names. Another one can be left there by an
     * earlier build with another configuration, and its tests prove nothing.
     */
    private fun productsConfigDir(
        productsRoot: Path,
        chosen: Path,
    ): Path {
        val named = XctestrunSanitizer.productsFoldersOf(chosen).filter { it.endsWith("-iphonesimulator") }
        val name = named.singleOrNull() ?: throw IOException("the chosen one names ${named.size} folders of simulator products, not one")
        val folder = productsRoot.resolve(name)
        if (Files.isSymbolicLink(folder) || !folder.isDirectory()) throw IOException("the build has no products folder $name")
        return folder
    }

    @Serializable
    private data class RuntimeList(
        val runtimes: List<RuntimeEntry> = emptyList(),
    )

    @Serializable
    private data class RuntimeEntry(
        val name: String = "",
        val identifier: String = "",
        val platform: String = "",
        val version: String = "",
        val isAvailable: Boolean = false,
        val supportedDeviceTypes: List<DeviceTypeEntry> = emptyList(),
    )

    @Serializable
    private data class DeviceTypeList(
        val devicetypes: List<DeviceTypeEntry> = emptyList(),
    )

    @Serializable
    private data class DeviceTypeEntry(
        val name: String = "",
        val identifier: String = "",
        val productFamily: String = "",
    )

    public companion object {
        private const val STAGE_PREFIX = "loop-ios-stage-"
        private const val EPHEMERAL_PREFIX = "loop-ios-test-"
        private const val SIMBOX_FILE = "s.dylib"
        private val BUNDLE_SUFFIXES = listOf(".app", ".appex", ".framework", ".xctest", ".xpc")
        private const val CANNOT_CHOOSE = "cannot choose the .xctestrun to run"

        /** The most `.xctestrun` files of one build that Loop reads: a scheme has one for each of its test plans. */
        private const val MAX_XCTESTRUNS = 50

        /** What a reason keeps of the name of a test plan, which agent code can choose. */
        private const val MAX_PLAN_NAME = 100

        /** The most test plans that a reason names. */
        private const val MAX_PLANS_NAMED = 10

        /** The exit code of `xcodebuild` for a command it refuses, and what it says of a test plan its scheme does not have. */
        private const val USAGE_EXIT = 64
        private const val NO_SUCH_PLAN = "does not have an associated test plan named"

        private const val RESULT_BUNDLE = "result.xcresult"
        private val RESULT_BUNDLE_HEADINGS = setOf("Writing result bundle at path:", "Test session results, code coverage, and logs:")
        private val WATCH_INTERVAL = 200.milliseconds
        private val JSON = Json { ignoreUnknownKeys = true }

        /**
         * Selects an available iOS runtime and a compatible iPhone device type from `xcrun simctl list runtimes -j`.
         * Ignores non-iOS runtimes, unavailable runtimes, and non-iPhone entries such as `iPod touch`.
         */
        public fun selectSimulatorFromRuntimesJson(
            json: String,
            requestedRuntime: String? = null,
        ): Pair<String, String>? {
            val parsed = runCatching { JSON.decodeFromString<RuntimeList>(json) }.getOrNull() ?: return null
            val iosRuntimes =
                parsed.runtimes.filter { rt ->
                    rt.isAvailable &&
                        (rt.platform.equals("iOS", ignoreCase = true) || rt.identifier.contains("SimRuntime.iOS-"))
                }
            val matching =
                if (requestedRuntime != null) {
                    iosRuntimes.filter { it.identifier == requestedRuntime || it.name == requestedRuntime }
                } else {
                    iosRuntimes
                }
            val chosenRuntime =
                matching.maxWithOrNull(compareBy<RuntimeEntry> { versionKey(it.version) }.thenBy { it.identifier })
                    ?: return null
            val iphone =
                chosenRuntime.supportedDeviceTypes.firstOrNull { it.name.startsWith("iPhone") }
                    ?: return null
            return iphone.identifier to chosenRuntime.identifier
        }

        private fun versionKey(version: String): String =
            version
                .split('.')
                .joinToString(".") { it.padStart(6, '0') }

        /** Builds the `xcodebuild build-for-testing` argument list run inside Loop's closed Seatbelt sandbox. */
        public fun buildForTestingArgs(
            spec: IosTestSpec,
            derivedData: Path,
            hostArch: String = SimboxBuilder.detectHostArch(),
        ): List<String> =
            buildList {
                add("xcodebuild")
                add("build-for-testing")
                if (spec.workspace != null) {
                    add("-workspace")
                    add(spec.workspace)
                } else if (spec.project != null) {
                    add("-project")
                    add(spec.project)
                }
                add("-scheme")
                add(spec.scheme)
                if (spec.testPlan != null) {
                    add("-testPlan")
                    add(spec.testPlan)
                }
                add("-destination")
                add("generic/platform=iOS Simulator")
                add("-derivedDataPath")
                add(derivedData.toString())
                add("-scmProvider")
                add("system")
                add("-IDEPackageSupportDisableManifestSandbox=YES")
                add("-IDEPackageSupportDisablePluginExecutionSandbox=YES")
                add("-skipMacroValidation")
                add("-skipPackagePluginValidation")
                add("ARCHS=$hostArch")
                add("ONLY_ACTIVE_ARCH=YES")
                add("ENABLE_PREVIEWS=NO")
                add("ENABLE_DEBUG_DYLIB=NO")
                add("CODE_SIGNING_ALLOWED=NO")
                add("OTHER_LDFLAGS=\$(inherited) -Wl,-headerpad,0x400")
                add("OTHER_SWIFT_FLAGS=\$(inherited) -Xfrontend -disable-sandbox")
            }

        /**
         * Builds the host-side `xcodebuild test-without-building` argument list. `xcodebuild` writes its logs and results in
         * [outputDir], a folder of Loop: by default each run leaves a new folder in the user's DerivedData, and one that
         * stops before the tests leaves a result bundle in the user's temporary folder.
         */
        public fun testWithoutBuildingArgs(
            xctestrun: Path,
            udid: String,
            outputDir: Path,
            onlyTesting: List<String> = emptyList(),
        ): List<String> =
            buildList {
                add("xcodebuild")
                add("test-without-building")
                add("-xctestrun")
                add(xctestrun.toString())
                add("-destination")
                add("id=$udid")
                add("-derivedDataPath")
                add(outputDir.resolve("DerivedData").toString())
                add("-resultBundlePath")
                add(outputDir.resolve(RESULT_BUNDLE).toString())
                // Clones of the simulator would boot without Loop's launchd_sim confinement.
                add("-parallel-testing-enabled")
                add("NO")
                for (filter in onlyTesting) {
                    add("-only-testing:$filter")
                }
            }
    }
}

/** Summarizes verbose `xcodebuild` output into concise pass/fail/error lines for verification evidence and broker replies. */
public object IosTestOutput {
    private val IMPORTANT =
        Regex(
            """(Test Suite |Test Case |Executed \d+ test|\*\* TEST |\*\* BUILD |: error:|fatal error:|BUILD FAILED|TEST FAILED|TEST SUCCEEDED|failed \()""",
        )

    public fun summarize(
        raw: String,
        exitCode: Int?,
        maxLines: Int = 25,
    ): String {
        val lines = raw.lines().map { it.trimEnd() }.filter { it.isNotBlank() }
        if (lines.isEmpty()) return if (exitCode == 0) "xcodebuild printed nothing." else "Tests failed (exit $exitCode)."
        val interesting = lines.filter { IMPORTANT.containsMatchIn(it) }
        // A run that failed before any test ran prints only its closing banner among these: its reason is in the tail.
        val explains = if (exitCode == 0) interesting.isNotEmpty() else interesting.any { !it.startsWith("** ") }
        val chosen = if (explains) interesting.takeLast(maxLines) else lines.takeLast(maxLines)
        return chosen.joinToString("\n")
    }
}
