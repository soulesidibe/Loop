package loop.cli

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** How the simctl case of [AgentProfileSeatbeltTest] picks its simulator from `simctl list -j`, checked on text only. */
class SimulatorChoiceTest {
    @Test
    fun `boots a shut down iPhone of the newest installed iOS runtime`() {
        val plan = plan(runtimes(IOS_26_5, IOS_27_0, WATCH_12), devices(), bootOwn = false)

        val boot = assertIs<SimulatorPlan.Boot>(plan)
        assertEquals("C0000000-0000-0000-0000-000000000027", boot.device.udid)
        assertEquals("iOS 27.0", boot.runtime.name)
    }

    @Test
    fun `compares runtime versions as numbers`() {
        val plan = plan(runtimes(IOS_26_5, runtime("iOS-26-10", "iOS 26.10", "26.10")), devices(), bootOwn = false)

        assertEquals("iOS 26.10", assertIs<SimulatorPlan.Create>(plan).runtime.name)
    }

    @Test
    fun `never takes a runtime that is not installed`() {
        val missing = runtime("iOS-28-0", "iOS 28.0", "28.0", available = false)

        val plan = plan(runtimes(IOS_26_5, missing), devices(), bootOwn = false)

        assertEquals("iOS 26.5", assertIs<SimulatorPlan.Boot>(plan).runtime.name)
    }

    @Test
    fun `prefers a device of a stock name to one a project named`() {
        val plan =
            plan(
                runtimes(IOS_27_0),
                devices(
                    "iOS-27-0" to device("C1", "my-golden", "Shutdown"),
                    "iOS-27-0" to device("C2", "iPhone 18 Pro", "Shutdown"),
                    stock = emptyList(),
                ),
                bootOwn = false,
            )

        assertEquals("C2", assertIs<SimulatorPlan.Boot>(plan).device.udid)
    }

    @Test
    fun `uses a simulator already booted, of any installed iOS runtime`() {
        val booted = "iOS-26-5" to device("B1", "iPhone 17 Pro", "Booted")

        val plan = plan(runtimes(IOS_26_5, IOS_27_0), devices(booted), bootOwn = false)

        val use = assertIs<SimulatorPlan.UseBooted>(plan)
        assertEquals("B1", use.device.udid)
        assertEquals("iOS 26.5", use.runtime.name)
    }

    @Test
    fun `boots its own when asked to, even with one booted`() {
        val booted = "iOS-27-0" to device("B1", "iPhone 18 Pro", "Booted")

        val plan = plan(runtimes(IOS_27_0), devices(booted), bootOwn = true)

        assertEquals("C0000000-0000-0000-0000-000000000027", assertIs<SimulatorPlan.Boot>(plan).device.udid)
    }

    @Test
    fun `creates an iPhone of the newest runtime when it has none shut down`() {
        val plan = plan(runtimes(IOS_26_5, IOS_27_0), devices(stock = STOCK.take(1)), bootOwn = false)

        val create = assertIs<SimulatorPlan.Create>(plan)
        assertEquals("com.apple.CoreSimulator.SimDeviceType.iPhone-18-Pro", create.deviceType)
        assertEquals("iOS 27.0", create.runtime.name)
    }

    @Test
    fun `has no simulator when no iOS runtime is installed`() {
        val plan = plan(runtimes(WATCH_12), devices(), bootOwn = false)

        assertIs<SimulatorPlan.NoRuntime>(plan)
    }

    private fun plan(
        runtimes: String,
        devices: String,
        bootOwn: Boolean,
    ): SimulatorPlan = SimulatorChoice.plan(SimulatorChoice.runtimes(runtimes), SimulatorChoice.devices(devices), bootOwn)

    private fun runtimes(vararg runtimes: String) = """{"runtimes": [${runtimes.joinToString(",")}]}"""

    /** The devices of each runtime, [STOCK] and then [extra]. */
    private fun devices(
        vararg extra: Pair<String, String>,
        stock: List<Pair<String, String>> = STOCK,
    ): String =
        (stock + extra).groupBy({ it.first }, { it.second }).entries.joinToString(",", """{"devices": {""", "}}") { (runtime, list) ->
            "\"$RUNTIME_PREFIX$runtime\": [${list.joinToString(",")}]"
        }

    private companion object {
        const val RUNTIME_PREFIX = "com.apple.CoreSimulator.SimRuntime."

        fun runtime(
            id: String,
            name: String,
            version: String,
            platform: String = "iOS",
            available: Boolean = true,
        ) = """{"identifier": "$RUNTIME_PREFIX$id", "name": "$name", "version": "$version", "platform": "$platform",
            |"isAvailable": $available, "supportedDeviceTypes": [
            |{"identifier": "com.apple.CoreSimulator.SimDeviceType.iPad-Air", "productFamily": "iPad"},
            |{"identifier": "com.apple.CoreSimulator.SimDeviceType.iPhone-18-Pro", "productFamily": "iPhone"}]}
            """.trimMargin()

        fun device(
            udid: String,
            name: String,
            state: String,
            type: String = "iPhone-18-Pro",
        ) = """{"udid": "$udid", "name": "$name", "state": "$state", "isAvailable": true,
            |"deviceTypeIdentifier": "com.apple.CoreSimulator.SimDeviceType.$type"}
            """.trimMargin()

        val IOS_26_5 = runtime("iOS-26-5", "iOS 26.5", "26.5")
        val IOS_27_0 = runtime("iOS-27-0", "iOS 27.0", "27.0")
        val WATCH_12 = runtime("watchOS-12-0", "watchOS 12.0", "12.0", platform = "watchOS")

        /** A stock shut down iPhone of iOS 26.5 and one of iOS 27.0. */
        val STOCK =
            listOf(
                "iOS-26-5" to device("C0000000-0000-0000-0000-000000000265", "iPhone 17 Pro", "Shutdown"),
                "iOS-27-0" to device("C0000000-0000-0000-0000-000000000027", "iPhone 18 Pro", "Shutdown"),
            )
    }
}
