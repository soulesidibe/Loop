package loop.api

import java.util.concurrent.CopyOnWriteArrayList

/**
 * The fake sandbox provider (m5-18): every sandbox it makes records the commands and the profiles it got, starts the
 * command unwrapped and hands back the scripted [denials] once the process ended, so core tests check which profile each
 * process got and what becomes of a denial, without macOS.
 */
public class FakeSandboxProvider(
    override val kind: String = KIND,
    private val denials: List<SandboxDenial> = emptyList(),
) : SandboxProvider {
    private val made = CopyOnWriteArrayList<FakeSandbox>()

    /** Every command the sandboxes of this provider wrapped, in order. */
    public val wrapped: List<FakeSandbox.Wrapped> get() = made.flatMap { it.wrapped }

    override fun create(): FakeSandbox = FakeSandbox(kind, denials).also { made += it }

    public companion object {
        /** The kind of the fake sandbox. */
        public const val KIND: String = "fake"
    }
}

/** A sandbox that records what it wrapped, runs it unwrapped and returns [denials] after each process. */
public class FakeSandbox(
    override val kind: String = FakeSandboxProvider.KIND,
    private val denials: List<SandboxDenial> = emptyList(),
) : Sandbox {
    private val calls = CopyOnWriteArrayList<Wrapped>()

    /** One [wrap] call: the command and the profile it got. */
    public data class Wrapped(
        public val command: SandboxCommand,
        public val profile: SandboxProfile,
    )

    /** Every [wrap] call, in order. */
    public val wrapped: List<Wrapped> get() = calls.toList()

    override fun wrap(
        command: SandboxCommand,
        profile: SandboxProfile,
    ): SandboxedCommand {
        calls += Wrapped(command, profile)
        return object : SandboxedCommand {
            override val argv: List<String> = command.argv
            override val environment: Map<String, String> = command.environment

            override fun denials(): List<SandboxDenial> = denials
        }
    }
}
