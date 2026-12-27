package loop.core.audit

import loop.api.IncompleteDenialsException
import loop.api.Sandbox
import loop.api.SandboxCommand
import loop.api.SandboxDenial
import loop.api.SandboxProfile
import loop.api.SandboxedCommand
import loop.core.sandbox.CheckSandbox
import loop.core.sandbox.DenyList
import loop.core.sandbox.HostPaths
import loop.core.sandbox.SandboxConfig
import java.nio.file.Path

/**
 * A [sandbox] that hands back the denials the audit would call a violation before the others. Whatever starts a process
 * keeps only its first [kept] denials, so a process that is denied that many harmless paths first would otherwise hide a
 * read of `~/.ssh`. Each different denial of a deny list path or executable ([denyPaths]) comes first, once, in the order
 * the sandbox gave them, then every other one in order. No denial is added or lost, so the count past the cap is the same.
 * At most [kept] denials are handed back unchanged. [denyPaths] is read only when there are more; when it cannot be read,
 * they keep their order, and the cap still says that some are missing.
 */
class ForbiddenFirstSandbox(
    private val sandbox: Sandbox,
    private val kept: Int = CheckSandbox.MAX_DENIALS,
    denyPaths: () -> DenyPaths,
) : Sandbox {
    private val denyPaths by lazy(denyPaths)

    override val kind: String get() = sandbox.kind

    override fun wrap(
        command: SandboxCommand,
        profile: SandboxProfile,
    ): SandboxedCommand = Wrapped(sandbox.wrap(command, profile))

    override fun wrap(
        command: SandboxCommand,
        profile: SandboxProfile,
        recordDenials: Boolean,
    ): SandboxedCommand = Wrapped(sandbox.wrap(command, profile, recordDenials))

    private inner class Wrapped(
        private val wrapped: SandboxedCommand,
    ) : SandboxedCommand by wrapped {
        override fun denials(): List<SandboxDenial> =
            try {
                forbiddenFirst(wrapped.denials())
            } catch (e: IncompleteDenialsException) {
                if (e.denials.size <= kept) throw e
                throw IncompleteDenialsException(e.message.orEmpty(), forbiddenFirst(e.denials)).apply { initCause(e) }
            }
    }

    private fun forbiddenFirst(denials: List<SandboxDenial>): List<SandboxDenial> {
        if (denials.size <= kept) return denials
        val paths = runCatching { denyPaths }.getOrElse { return denials }
        // A process is denied the same few targets again and again, and a match reads the file system: one per target.
        val forbidden = HashMap<String, Boolean>()
        val seen = HashSet<SandboxDenial>()
        val (first, rest) = denials.partition { forbidden.getOrPut(it.target) { paths.matches(it.target) } && seen.add(it) }
        return first + rest
    }

    companion object {
        /**
         * [sandbox] with the deny paths of the audit of an attempt ([AttemptAudits.denyPaths]): the secrets of the home
         * and the keychain file of [host], the holdouts of [loopHome], `sandbox.deny_read` of [config] and [deny].
         */
        fun of(
            sandbox: Sandbox,
            config: SandboxConfig,
            deny: DenyList,
            loopHome: Path,
            host: () -> HostPaths,
        ): Sandbox =
            ForbiddenFirstSandbox(sandbox) {
                val paths = host()
                DenyPaths.of(loopHome, paths.home, paths.keychainFile, deny, config.denyRead)
            }
    }
}
