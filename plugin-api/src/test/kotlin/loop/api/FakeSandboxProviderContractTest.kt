package loop.api

import org.junit.jupiter.api.Nested
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * m5-18: [SandboxProviderContract] against the fake sandbox of the test fixtures, which records the profile it got, runs
 * the command unwrapped and returns its scripted denials, then against sandboxes that break one rule each.
 */
class FakeSandboxProviderContractTest : SandboxProviderContract() {
    private val provider = FakeSandboxProvider(denials = DENIALS)

    override fun provider(): SandboxProvider = provider

    override fun profilesSeen(): List<SandboxProfile> = provider.wrapped.map { it.profile }

    override fun deniedProbe(workspace: Path): DeniedProbe = DeniedProbe(listOf("sh", "-c", "cat /secret || true"), DENIALS)

    @Test
    fun `the fake records the command it wrapped, unchanged`() {
        val sandbox = FakeSandboxProvider().create()
        val command = SandboxCommand(listOf("echo", "hi"), Path.of("/work"), mapOf("A" to "1"))

        val wrapped = sandbox.wrap(command, SandboxProfile())

        assertEquals(listOf("echo", "hi"), wrapped.argv)
        assertEquals(mapOf("A" to "1"), wrapped.environment)
        assertEquals(listOf(command), sandbox.wrapped.map { it.command })
    }

    /** One wrong sandbox per rule: each one fails the case named. */
    @Nested
    inner class BrokenSandboxes {
        private fun contract(wrap: (SandboxCommand, SandboxProfile) -> SandboxedCommand): SandboxProviderContract =
            object : SandboxProviderContract() {
                val seen = mutableListOf<SandboxProfile>()

                override fun provider(): SandboxProvider =
                    object : SandboxProvider {
                        override val kind = "broken"

                        override fun create(): Sandbox =
                            object : Sandbox {
                                override val kind = "broken"

                                override fun wrap(
                                    command: SandboxCommand,
                                    profile: SandboxProfile,
                                ): SandboxedCommand = wrap(command, profile)
                            }
                    }

                override fun profilesSeen(): List<SandboxProfile> = seen

                override fun deniedProbe(workspace: Path): DeniedProbe = DeniedProbe(listOf("true"), DENIALS)
            }

        @Test
        fun `a sandbox that drops the environment fails`() {
            val contract = contract { command, _ -> unwrapped(command.argv, emptyMap(), DENIALS) }

            assertFailsWith<AssertionError> { contract.`the wrapped command runs in its folder with its environment`() }
        }

        @Test
        fun `a sandbox that never saw the profile fails`() {
            val contract = contract { command, _ -> unwrapped(command.argv, command.environment, DENIALS) }

            assertFailsWith<AssertionError> { contract.`the profile reaches the sandbox`() }
        }

        @Test
        fun `a sandbox that loses its denials fails`() {
            val contract = contract { command, _ -> unwrapped(command.argv, command.environment, emptyList()) }

            assertFailsWith<AssertionError> { contract.`the denials come back once the process ended`() }
        }

        private fun unwrapped(
            argv: List<String>,
            environment: Map<String, String>,
            denials: List<SandboxDenial>,
        ): SandboxedCommand =
            object : SandboxedCommand {
                override val argv = argv
                override val environment = environment

                override fun denials() = denials
            }
    }

    private companion object {
        val DENIALS = listOf(SandboxDenial("file-read-data", "/secret"), SandboxDenial("process-exec", "/opt/homebrew/bin/gh"))
    }
}
