package loop.cli

import loop.api.IncompleteDenialsException
import loop.api.Sandbox
import loop.api.SandboxCommand
import loop.api.SandboxDenial
import loop.api.SandboxProfile
import loop.api.SandboxedCommand

/**
 * The reads of the denials of the runners' and reviewers' processes, which can take a minute after a kill, so `loop run`
 * can [end] them all when it stops: its shutdown waits a few seconds only, and no attempt it cancels is audited. A read
 * under way is interrupted and keeps what it had, a later one is not started, and both say that they are incomplete.
 */
class DenialReads {
    private val reading = mutableSetOf<Thread>()
    private var ended = false

    /** Ends every read, now and later; safe to call twice, from any thread. */
    @Synchronized
    fun end() {
        ended = true
        reading.forEach { it.interrupt() }
    }

    /** [sandbox], whose denials are read as before until [end]. */
    fun of(sandbox: Sandbox): Sandbox =
        object : Sandbox {
            override val kind: String get() = sandbox.kind

            override fun wrap(
                command: SandboxCommand,
                profile: SandboxProfile,
            ): SandboxedCommand = ending(sandbox.wrap(command, profile))

            override fun wrap(
                command: SandboxCommand,
                profile: SandboxProfile,
                recordDenials: Boolean,
            ): SandboxedCommand = ending(sandbox.wrap(command, profile, recordDenials))
        }

    private fun ending(wrapped: SandboxedCommand): SandboxedCommand =
        object : SandboxedCommand by wrapped {
            override fun denials(): List<SandboxDenial> {
                if (!begin()) throw IncompleteDenialsException(STOPPING, emptyList())
                val read = runCatching { wrapped.denials() }
                val interrupted = finish()
                return read.getOrElse { e ->
                    if (!interrupted) throw e
                    throw IncompleteDenialsException(STOPPING, (e as? IncompleteDenialsException)?.denials.orEmpty())
                }
            }
        }

    /** False once [end] was called: the read must not start. */
    @Synchronized
    private fun begin(): Boolean = !ended && reading.add(Thread.currentThread())

    /** True when [end] interrupted this read; the interrupt goes no further than it. */
    @Synchronized
    private fun finish(): Boolean {
        reading -= Thread.currentThread()
        if (ended) Thread.interrupted()
        return ended
    }

    private companion object {
        const val STOPPING = "Loop is stopping, so the sandbox denials were not all read"
    }
}
