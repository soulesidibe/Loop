package loop.runner.acp

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import loop.api.AgentRunner
import loop.api.AgentRunnerContract
import loop.api.FakeRunnerSandbox
import loop.api.FakeSandbox
import loop.api.RunnerEvent
import loop.api.RunnerSandbox
import loop.api.SandboxDenial
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Runs the full Loop [AgentRunnerContract] against [AcpRunner] with `preset: agy`. Since m5-22b the runner declares
 * the `sandbox` capability, so the contract's sandbox case runs the probe wrapped ([sandboxedRunner]); the cases below
 * observe what the sandboxed probe declares with a fake Seatbelt sandbox, since m5-22b in its agent home.
 */
class AcpRunnerContractTest : AgentRunnerContract() {
    private var counter = 0

    @Test
    fun `m5-22a with a fake seatbelt sandbox the probe runs wrapped, declares its gemini dir, drops --sandbox and reports a denial`() {
        val denial = SandboxDenial("file-write-create", "/denied/by/the/fake")
        val fake = FakeRunnerSandbox(Files.createDirectories(scratch.resolve("loop-home")))
        val seatbelt = FakeSandbox(kind = "seatbelt", denials = listOf(denial))
        val sandbox =
            object : RunnerSandbox by fake {
                override val sandbox = seatbelt
            }
        val report = scratch.resolve("sandboxed-report")
        val runner = sandboxedProbe(report, sandbox)

        val events = runBlocking { runner.run(context(mapOf(PROBE_ENV to "probe-value")), "").toList() }

        assertEquals(listOf(workspace.toRealPath().toString(), "probe-value"), report.readLines())
        assertTrue(runner.capabilities.sandbox, "the runner declares the sandbox capability since m5-22b")
        val wrapped = seatbelt.wrapped.single()
        assertEquals(workspace.toRealPath(), wrapped.command.cwd.toRealPath())
        assertFalse("--sandbox" in wrapped.command.argv, "agy's own sandbox is dropped under seatbelt: ${wrapped.command.argv}")
        val geminiDir = wrapped.command.argv[wrapped.command.argv.indexOf("--gemini-dir") + 1]
        val declared = fake.processes.single()
        val agentHome = AgyAgentHome.of(fake.loopHome)
        assertEquals(agentHome.root.toString(), wrapped.command.environment["HOME"])
        assertTrue(geminiDir.startsWith("../"), geminiDir)
        assertEquals(
            agentHome.root
                .resolve(geminiDir)
                .normalize()
                .toRealPath(),
            declared.temp.toRealPath(),
        )
        assertEquals(agentHome.needs().copy(pseudoTerminal = true), declared.needs)
        assertEquals(listOf(agentHome.agentKeychain.keychains), declared.needs.stateFolders)
        assertEquals(AgySandbox.HOSTS, declared.needs.hosts)
        val expectedBinary = Path.of(wrapped.command.argv.first()).toAbsolutePath().normalize()
        val expectedBinaries = listOf(expectedBinary, expectedBinary.toRealPath()).distinct()
        assertEquals(3 + expectedBinaries.size, declared.files.size, "the gemini dir's nodes and the agy binary: ${declared.files}")
        expectedBinaries.forEach { path -> assertTrue(path in declared.files, "expected $path in ${declared.files}") }
        val tmpdir = Path.of(checkNotNull(wrapped.command.environment["TMPDIR"]))
        assertEquals(declared.temp, tmpdir.parent)
        assertFalse(tmpdir.exists(), "the temporary folder $tmpdir is removed at the stop")
        assertTrue(agentHome.defaultGeminiDir.resolve("antigravity-cli/settings.json").exists(), "the agent home's config is written")
        val denied = events.filterIsInstance<RunnerEvent.SandboxDenied>()
        assertTrue(denied.any { it.operation == denial.operation && it.target == denial.target }, "events: $events")
        assertIs<RunnerEvent.TurnCompleted>(events.last(), "the denial known at the stop comes before the end: $events")
    }

    @Test
    fun `m5-22a under another sandbox kind agy keeps its own --sandbox`() {
        val fake = FakeRunnerSandbox(Files.createDirectories(scratch.resolve("loop-home")))
        val runner = sandboxedProbe(scratch.resolve("other-report"), fake)

        val events = runBlocking { runner.run(context(), "").toList() }

        assertIs<RunnerEvent.TurnCompleted>(events.last(), "$events")
        assertContains(
            fake.sandbox.wrapped
                .single()
                .command.argv,
            "--sandbox",
        )
    }

    /** The probe agent of [succeedingRunner], writing [report], wrapped by [sandbox]. */
    private fun sandboxedProbe(
        report: Path,
        sandbox: RunnerSandbox,
    ): AcpRunner {
        val plain = succeedingRunner(report) as AcpRunner
        val fakeHome = scratch.resolve("home-${++counter}").createDirectories()
        return AcpRunner(
            settings = plain.settings,
            hostEnv = mapOf("PATH" to System.getenv("PATH"), "HOME" to fakeHome.toString()),
            allowedEnvNames = emptySet(),
            addedEnv = emptyMap(),
            launchProcess = loop.runner.process.ProcessGroupLauncher(maxLineBytes = AcpFraming.MAX_LINE_BYTES)::launch,
            runnerSandbox = sandbox,
            unlockAgentHome = { Result.success(Unit) },
        )
    }

    override fun sandboxedRunner(
        report: Path,
        sandbox: RunnerSandbox,
    ): AgentRunner = sandboxedProbe(report, sandbox)

    override fun succeedingRunner(report: Path): AgentRunner {
        val dir = scratch.resolve("contract-ok-${++counter}").createDirectories()
        val script = dir.resolve("agy")
        // Small bash server that handles initialize, session/new or session/load, session/set_model,
        // and any number of session/prompt turns (reporting occupancy + usage on each turn).
        script.writeText(
            """
            #!/bin/bash
            { pwd -P; printf '%s\n' "${'$'}{$PROBE_ENV-}"; } > '$report'
            while IFS= read -r line; do
              case "${'$'}line" in
                *'"method":"initialize"'*)
                  printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentInfo":{"name":"Antigravity ACP Server","version":"${AcpSettings.PINNED_AGY_VERSION}"},"agentCapabilities":{"loadSession":true}}}'
                  ;;
                *'"method":"session/new"'*)
                  printf '%s\n' '{"jsonrpc":"2.0","id":2,"result":{"sessionId":"contract-session-1"}}'
                  ;;
                *'"method":"session/load"'*)
                  printf '%s\n' '{"jsonrpc":"2.0","id":2,"result":{"sessionId":"contract-session-1"}}'
                  ;;
                *'"method":"session/set_model"'*)
                  printf '%s\n' '{"jsonrpc":"2.0","id":3,"result":{"modelId":"gemini-4-neon-high"}}'
                  ;;
                *'"method":"session/prompt"'*)
                  id=$(printf '%s' "${'$'}line" | sed -n 's/.*"id":\([0-9][0-9]*\).*/\1/p')
                  printf '%s\n' '{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"contract-session-1","update":{"sessionUpdate":"usage_update","used":1024,"size":1048576}}}'
                  printf '{"jsonrpc":"2.0","id":%s,"result":{"stopReason":"end_turn","usage":{"inputTokens":500,"cachedReadTokens":500,"cachedWriteTokens":0,"outputTokens":24,"totalTokens":1024}}}\n' "${'$'}id"
                  ;;
              esac
            done
            exit 0
            """.trimIndent() + "\n",
        )
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"))
        return agyRunner("'$script' acp")
    }

    override fun failingRunner(): AgentRunner {
        val server =
            FakeAcpServer.write(scratch.resolve("contract-fail-${++counter}")) {
                initialize(id = 1)
                sessionNew(id = 2, sessionId = "contract-fail")
                sessionSetModel(id = 3, configUpdateModelId = "gemini-4-neon-high", sessionId = "contract-fail")
                awaitClient()
                error(id = 4, code = -32603, message = "Internal agent error")
            }
        return agyRunner(server.agyCommand)
    }

    override fun hangingRunner(pidFile: Path): AgentRunner {
        val server =
            FakeAcpServer.write(scratch.resolve("contract-hang-${++counter}")) {
                shell("sleep 60 &")
                shell("echo \$\$ > '$pidFile'")
                shell("wait")
            }
        return agyRunner(server.agyCommand)
    }

    override fun exitsWithoutResultRunner(): AgentRunner {
        val server =
            FakeAcpServer.write(scratch.resolve("contract-exit-${++counter}")) {
                initialize(id = 1)
                sessionNew(id = 2, sessionId = "contract-exit")
                sessionSetModel(id = 3, configUpdateModelId = "gemini-4-neon-high", sessionId = "contract-exit")
                awaitClient()
                exit(0)
            }
        return agyRunner(server.agyCommand)
    }

    override fun inputRequiredRunner(): AgentRunner {
        val server =
            FakeAcpServer.write(scratch.resolve("contract-input-${++counter}")) {
                initialize(id = 1)
                sessionNew(id = 2, sessionId = "contract-input")
                sessionSetModel(id = 3, configUpdateModelId = "gemini-4-neon-high", sessionId = "contract-input")
                awaitClient()
                request(id = 99, method = "session/request_user_input", params = buildJsonObject { put("prompt", "Need input") })
                shell("sleep 30")
            }
        return agyRunner(server.agyCommand)
    }

    override fun unavailableRunner(): AgentRunner {
        val server =
            FakeAcpServer.write(scratch.resolve("contract-unavail-${++counter}")) {
                initialize(id = 1)
                sessionNew(id = 2, sessionId = "contract-unavail")
                sessionSetModel(id = 3, configUpdateModelId = "gemini-4-neon-high", sessionId = "contract-unavail")
                awaitClient()
                error(id = 4, code = -32000, message = "429 Too Many Requests: quota exceeded")
            }
        return agyRunner(server.agyCommand)
    }

    private fun agyRunner(command: String): AcpRunner {
        val fakeHome = scratch.resolve("home-${++counter}").createDirectories()
        return AcpRunner(
            settings =
                AcpSettings(
                    command = command,
                    preset = AcpSettings.PRESET_AGY,
                    model = "gemini-4-neon-high",
                    readTimeout = FakeAcpServer.READ_TIMEOUT,
                ),
            hostEnv = mapOf("PATH" to System.getenv("PATH"), "HOME" to fakeHome.toString()),
            allowedEnvNames = emptySet(),
            addedEnv = emptyMap(),
        )
    }
}
