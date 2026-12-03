package loop.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.opentest4j.TestAbortedException
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.PrintStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** An installed iOS simulator runtime, as `simctl list -j runtimes available` gives it. */
internal data class SimRuntime(
    val identifier: String,
    val name: String,
    val version: String,
    val iPhoneTypes: List<String>,
)

/** A simulator device, as `simctl list -j devices available` gives it, with the identifier of its runtime. */
internal data class SimDevice(
    val udid: String,
    val name: String,
    val state: String,
    val deviceType: String,
    val runtime: String,
)

/** What the simctl case does for a simulator. */
internal sealed interface SimulatorPlan {
    /** A simulator already booted, used as it is and left booted. */
    data class UseBooted(
        val device: SimDevice,
        val runtime: SimRuntime,
    ) : SimulatorPlan

    /** A shut down device the test boots and shuts down after. */
    data class Boot(
        val device: SimDevice,
        val runtime: SimRuntime,
    ) : SimulatorPlan

    /** No device to boot: the test creates one of [deviceType], boots it, then shuts it down and deletes it. */
    data class Create(
        val deviceType: String,
        val runtime: SimRuntime,
    ) : SimulatorPlan

    /** No iOS simulator runtime is installed, the one reason the simctl case skips. */
    data class NoRuntime(
        val reason: String,
    ) : SimulatorPlan
}

/** Picks the simulator of the simctl case from `simctl list -j`, never one whose runtime needs a download. */
internal object SimulatorChoice {
    private val json = Json { ignoreUnknownKeys = true }

    /** The installed iOS runtimes of `simctl list -j runtimes available`, with the iPhone types each supports. */
    fun runtimes(text: String): List<SimRuntime> =
        json
            .parseToJsonElement(text)
            .jsonObject["runtimes"]
            ?.jsonArray
            .orEmpty()
            .map { it.jsonObject }
            .filter { it.bool("isAvailable") && it.isIos() }
            .map { runtime ->
                SimRuntime(
                    identifier = runtime.string("identifier"),
                    name = runtime.string("name"),
                    version = runtime.string("version"),
                    iPhoneTypes =
                        (runtime["supportedDeviceTypes"] as? JsonArray)
                            .orEmpty()
                            .map { it.jsonObject }
                            .filter { it.string("productFamily") == "iPhone" }
                            .map { it.string("identifier") },
                )
            }

    /** The available devices of `simctl list -j devices available`, each with the identifier of its runtime. */
    fun devices(text: String): List<SimDevice> =
        (json.parseToJsonElement(text).jsonObject["devices"] as? JsonObject)
            .orEmpty()
            .flatMap { (runtime, list) ->
                list.jsonArray
                    .map { it.jsonObject }
                    .filter { it.bool("isAvailable") }
                    .map { SimDevice(it.string("udid"), it.string("name"), it.string("state"), it.string("deviceTypeIdentifier"), runtime) }
            }

    /**
     * A booted device of an installed iOS runtime when there is one and [bootOwn] is off. Otherwise a shut down iPhone of
     * the newest installed iOS runtime, a stock name (`iPhone ...`) before one a project named, or a new iPhone of that
     * runtime when it has none shut down.
     */
    fun plan(
        runtimes: List<SimRuntime>,
        devices: List<SimDevice>,
        bootOwn: Boolean,
    ): SimulatorPlan {
        val newest =
            runtimes.maxWithOrNull(compareBy(VERSION_ORDER) { it.version })
                ?: return SimulatorPlan.NoRuntime("no iOS simulator runtime is installed, so the simulator case cannot run")
        val byId = runtimes.associateBy { it.identifier }
        if (!bootOwn) {
            devices
                .filter { it.state == "Booted" && it.runtime in byId }
                .maxWithOrNull(compareBy(VERSION_ORDER) { byId.getValue(it.runtime).version })
                ?.let { return SimulatorPlan.UseBooted(it, byId.getValue(it.runtime)) }
        }
        val shutDown = devices.filter { it.runtime == newest.identifier && it.state == "Shutdown" && "iPhone" in it.deviceType }
        shutDown
            .sortedBy { !it.name.startsWith("iPhone") }
            .firstOrNull()
            ?.let { return SimulatorPlan.Boot(it, newest) }
        val type = newest.iPhoneTypes.firstOrNull() ?: error("the runtime ${newest.name} supports no iPhone, and has no iPhone shut down")
        return SimulatorPlan.Create(type, newest)
    }

    /** `26.10` after `26.5`: the dotted parts compared as numbers. */
    private val VERSION_ORDER =
        Comparator<String> { a, b ->
            val left = a.split(".").map { it.toIntOrNull() ?: 0 }
            val right = b.split(".").map { it.toIntOrNull() ?: 0 }
            (0 until maxOf(left.size, right.size))
                .map { left.getOrElse(it) { 0 }.compareTo(right.getOrElse(it) { 0 }) }
                .firstOrNull { it != 0 } ?: 0
        }

    private fun JsonObject.string(key: String): String = this[key]?.jsonPrimitive?.contentOrNull.orEmpty()

    private fun JsonObject.bool(key: String): Boolean = this[key]?.jsonPrimitive?.booleanOrNull == true

    /** `platform` where `simctl` gives it, else the runtime identifier. */
    private fun JsonObject.isIos(): Boolean =
        string("platform").ifEmpty { null }?.let { it == "iOS" }
            ?: string("identifier").startsWith("com.apple.CoreSimulator.SimRuntime.iOS-")
}

/**
 * The simulator of the simctl case, chosen and booted on a thread of its own from the moment it is made, so a first boot,
 * which takes minutes on a CI runner, overlaps the other cases of the class. [await] waits for it, at most [bound] after
 * the start. [close] shuts down and deletes only what it booted or created, a boot still running included. Each step and
 * the boot's elapsed time go to the test JVM's own descriptor 2, which reaches the Gradle output and the CI log.
 */
internal class SimulatorBoot(
    private val bootOwn: Boolean,
    private val boundSeconds: Long = BOUND_SECONDS,
) : AutoCloseable {
    /** A booted simulator: its UDID, a line naming it and its runtime, and whether the test booted it. */
    data class Ready(
        val udid: String,
        val label: String,
        val bootedByTest: Boolean,
    )

    private val console = PrintStream(FileOutputStream(FileDescriptor.err), true)
    private val started = System.nanoTime()
    private val lock = Any()
    private var closed = false
    private var running: Process? = null
    private var owned: String? = null
    private var created = false
    private val executor = Executors.newSingleThreadExecutor { Thread(it, "simulator-boot").apply { isDaemon = true } }
    private val ready: CompletableFuture<Ready> = CompletableFuture.supplyAsync(::prepare, executor)

    /** The booted simulator; aborts the case when no iOS runtime is installed, fails it when the boot failed or ran late. */
    fun await(): Ready {
        val left = boundSeconds - elapsedSeconds() + GRACE_SECONDS
        try {
            return ready.get(maxOf(left, GRACE_SECONDS), TimeUnit.SECONDS)
        } catch (e: TimeoutException) {
            throw AssertionError(
                "the simulator boot did not end within $boundSeconds seconds, ${elapsedSeconds()} seconds after it started",
                e,
            )
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
    }

    override fun close() {
        val (udid, delete) =
            synchronized(lock) {
                closed = true
                running?.destroyForcibly()
                owned to created
            }
        executor.shutdownNow()
        if (udid == null) return
        val shutDown = simctl(listOf("shutdown", udid), SHUTDOWN_SECONDS, check = false).trim().ifEmpty { "done" }
        say("shut down the simulator $udid it booted: $shutDown")
        if (delete) {
            val deleted = simctl(listOf("delete", udid), SHUTDOWN_SECONDS, check = false).trim().ifEmpty { "done" }
            say("deleted the simulator $udid it created: $deleted")
        }
    }

    private fun prepare(): Ready {
        val listed =
            runCatching {
                SimulatorChoice.plan(
                    SimulatorChoice.runtimes(simctl(listOf("list", "-j", "runtimes", "available"), LIST_SECONDS)),
                    SimulatorChoice.devices(simctl(listOf("list", "-j", "devices", "available"), LIST_SECONDS)),
                    bootOwn,
                )
            }
        val plan =
            listed.getOrElse {
                throw TestAbortedException("simctl cannot list the simulators, so no iOS simulator runtime is usable: ${it.message}", it)
            }
        return when (plan) {
            is SimulatorPlan.NoRuntime -> {
                say("the simulator case will skip: ${plan.reason}")
                throw TestAbortedException(plan.reason)
            }
            is SimulatorPlan.UseBooted -> {
                val ready = Ready(plan.device.udid, "${plan.device.name} (${plan.device.udid}), ${plan.runtime.name}", bootedByTest = false)
                say("the simulator case uses the simulator already booted: ${ready.label}")
                ready
            }
            is SimulatorPlan.Boot -> boot(plan.device.udid, "${plan.device.name} (${plan.device.udid}), ${plan.runtime.name}")
            is SimulatorPlan.Create -> {
                val udid =
                    synchronized(lock) {
                        check(!closed) { "the class ended before the simulator was created" }
                        simctl(listOf("create", CREATED_NAME, plan.deviceType, plan.runtime.identifier), LIST_SECONDS).trim().also {
                            owned = it
                            created = true
                        }
                    }
                boot(udid, "$CREATED_NAME ($udid, created as ${plan.deviceType}), ${plan.runtime.name}")
            }
        }
    }

    private fun boot(
        udid: String,
        label: String,
    ): Ready {
        say("booting the simulator $label in the background, for at most $boundSeconds seconds")
        val bootStarted = System.nanoTime()
        val process =
            synchronized(lock) {
                check(!closed) { "the class ended before the simulator $label booted" }
                owned = udid
                ProcessBuilder("xcrun", "simctl", "bootstatus", udid, "-b").redirectErrorStream(true).start().also { running = it }
            }
        val output = CompletableFuture.supplyAsync { process.inputStream.readAllBytes().decodeToString() }
        val left = boundSeconds - elapsedSeconds()
        if (!process.waitFor(maxOf(left, 1), TimeUnit.SECONDS)) {
            process.destroyForcibly()
            val said =
                output
                    .get(10, TimeUnit.SECONDS)
                    .lines()
                    .takeLast(5)
                    .joinToString(" | ")
            throw AssertionError(
                "xcrun simctl bootstatus $udid -b did not end within $boundSeconds seconds of the class's start; $label; last output: $said",
            )
        }
        val said = output.get(10, TimeUnit.SECONDS)
        val seconds = (System.nanoTime() - bootStarted) / 1_000_000_000.0
        if (process.exitValue() != 0) {
            throw AssertionError(
                "xcrun simctl bootstatus $udid -b failed, exit ${process.exitValue()}, after %.1f seconds: $said".format(seconds),
            )
        }
        say("booted the simulator $label in %.1f seconds".format(seconds))
        return Ready(udid, label, bootedByTest = true)
    }

    private fun simctl(
        args: List<String>,
        timeoutSeconds: Long,
        check: Boolean = true,
    ): String {
        val process = ProcessBuilder(listOf("xcrun", "simctl") + args).redirectErrorStream(true).start()
        val output = CompletableFuture.supplyAsync { process.inputStream.readAllBytes().decodeToString() }
        if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            if (check) error("xcrun simctl ${args.joinToString(" ")} did not end within $timeoutSeconds seconds")
            return "did not end within $timeoutSeconds seconds"
        }
        val said = output.get(10, TimeUnit.SECONDS)
        if (check && process.exitValue() != 0) error("xcrun simctl ${args.joinToString(" ")} failed, exit ${process.exitValue()}: $said")
        return said
    }

    private fun elapsedSeconds(): Long = (System.nanoTime() - started) / 1_000_000_000

    private fun say(line: String) = console.println("AgentProfileSeatbeltTest simulator: $line")

    private companion object {
        /** A first boot on GitHub's x64 macOS runner took over 5 minutes. */
        const val BOUND_SECONDS = 15 * 60L
        const val GRACE_SECONDS = 30L
        const val LIST_SECONDS = 180L
        const val SHUTDOWN_SECONDS = 120L
        const val CREATED_NAME = "loop-seatbelt-probe"
    }
}
