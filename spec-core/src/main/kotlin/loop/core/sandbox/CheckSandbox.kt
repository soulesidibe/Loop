package loop.core.sandbox

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withTimeoutOrNull
import loop.api.IncompleteDenialsException
import loop.api.ResourceDeclaration
import loop.api.ResourceProvider
import loop.api.ResourceSandboxNeeds
import loop.api.Sandbox
import loop.api.SandboxDenial
import loop.api.SandboxProfile
import loop.api.SandboxedCommand
import loop.core.audit.ForbiddenFirstSandbox
import loop.core.verify.CheckProcess
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import kotlin.io.path.isDirectory
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * The sandbox of the checks and holdout checks Loop starts itself (m5-23, story 153): every profile is built in the core
 * ([Profiles.check], [Profiles.holdout]) from the workflow's `sandbox:` block [config], its deny list [deny], the check's
 * workspace and the [host]'s paths, and each process is wrapped by [sandbox], the provider's. Each check process gets a
 * temporary folder of its own under [tempRoot], its `TMPDIR`, removed once it ended; `loop run` gives [TEMP_ROOT] (m5-40),
 * where the path of a socket its tests bind stays short. A workspace reads the objects it
 * borrows from the project only when they are the project's object folder [projectObjects], null outside clone mode.
 * A check that holds a resource gets what the [resources] of its kind need (m5-26).
 */
class CheckSandbox(
    sandbox: Sandbox,
    private val config: SandboxConfig,
    private val deny: DenyList,
    private val loopHome: Path,
    private val workspaceRoot: Path,
    private val host: HostPaths,
    private val tempRoot: Path = Path.of(System.getProperty("java.io.tmpdir")),
    private val projectObjects: Path? = null,
    private val resources: CheckResources = CheckResources.NONE,
) {
    /** The provider's sandbox, a check's forbidden denials first ([ForbiddenFirstSandbox]), so [MAX_DENIALS] never cuts them off. */
    val sandbox: Sandbox = ForbiddenFirstSandbox.of(sandbox, config, deny, loopHome) { host }

    /**
     * The profile of a check of the kind [process] in [workspace], with its own temporary folder [temp], holding a
     * resource of the kind [resource], null for none. With [networkProxy], the check runs behind its attempt's network
     * proxy (m5-33) and reaches only the loopback interface. The build makes each missing folder the resource grants that
     * gets a rule of its own ([Profiles.grantedFolders]), never through a link, so the profile pins it. Throws when the
     * profile cannot be built or a folder cannot be made.
     */
    fun profile(
        process: CheckProcess,
        workspace: Path,
        temp: Path,
        resource: String? = null,
        networkProxy: Boolean = false,
    ): SandboxProfile {
        val needs = resource?.let { resources.needs(it, host.home, workspace) } ?: ResourceSandboxNeeds.NONE
        val attempt =
            AttemptPaths(
                workspace = workspace,
                workspaceRoot = workspaceRoot,
                temp = temp,
                loopHome = loopHome,
                sharedObjects = sharedObjects(workspace, projectObjects),
                networkProxy = networkProxy,
            )
        return when (process) {
            CheckProcess.CHECK -> Profiles.check(config, deny, attempt, host, needs)
            CheckProcess.HOLDOUT -> Profiles.holdout(config, deny, attempt, host, needs)
        }.getOrThrow()
    }

    /** The environment of a check in [workspace] from the [env] it would get, its own [temp] as `TMPDIR` ([Profiles.environment]). */
    fun environment(
        env: Map<String, String>,
        workspace: Path,
        temp: Path,
    ): Map<String, String> = Profiles.environment(config, env, workspace, temp)

    /**
     * A new temporary folder for one check process, readable and writable by its owner only, named under Loop's prefix, so
     * every other profile denies it.
     */
    fun newTemp(): Path = Files.createTempDirectory(Files.createDirectories(tempRoot), TEMP_PREFIX)

    /**
     * What the sandbox denied the ended process of [wrapped], at most [MAX_DENIALS] of them, waited for at most
     * [DENIALS_TIMEOUT], with what of them is known to be lost ([CheckDenials.gap]). Like the shared start of the runners:
     * a sandbox that fails, reads only part, or does not answer in time leaves a gap, never an error.
     */
    suspend fun denials(wrapped: SandboxedCommand): CheckDenials {
        val asked = CompletableFuture.supplyAsync { runCatching { wrapped.denials() } }
        val read =
            try {
                withTimeoutOrNull(DENIALS_TIMEOUT) { asked.await() }
            } catch (e: CancellationException) {
                asked.cancel(true)
                throw e
            }
        if (read == null) {
            asked.cancel(true)
            return CheckDenials(
                emptyList(),
                DenialsGap(null, "the ${sandbox.kind} sandbox did not hand back its denials within $DENIALS_TIMEOUT"),
            )
        }
        val denials =
            read.getOrElse { e ->
                if (e is IncompleteDenialsException) {
                    val reason = "the ${sandbox.kind} sandbox read only some of its denials: ${e.message}"
                    return CheckDenials(e.denials.take(MAX_DENIALS), DenialsGap(null, reason))
                }
                return CheckDenials(
                    emptyList(),
                    DenialsGap(null, "the ${sandbox.kind} sandbox could not hand back its denials: ${e.message ?: e}"),
                )
            }
        if (denials.size <= MAX_DENIALS) return CheckDenials(denials, null)
        val reason = "the sandbox handed back ${denials.size} denials, more than the $MAX_DENIALS kept"
        return CheckDenials(denials.take(MAX_DENIALS), DenialsGap(denials.size - MAX_DENIALS, reason))
    }

    companion object {
        /** The longest wait for a sandbox's denials once a check ended, the shared start's. */
        val DENIALS_TIMEOUT: Duration = 4.minutes

        /** The most denials one check process hands back, the shared start's; the rest are counted, not kept. */
        const val MAX_DENIALS: Int = 1000

        /**
         * The name of a check's temporary folder starts with it, under [Profiles.LOOP_ENTRY_PREFIX]: every profile denies it
         * but the check's own, which excepts its folder.
         */
        const val TEMP_PREFIX = Profiles.LOOP_ENTRY_PREFIX + "-check-"

        /**
         * Where `loop run` makes the checks' temporary folders (m5-40): the real path of `/tmp`, `/private/tmp` on macOS.
         * Short, so a socket the check's tests bind in a folder of their own there, the broker socket of a `loop run` they
         * start, `<TMPDIR>/loop/<8>.sock` of 62 bytes for example, stays under the 102 bytes the JDK binds on macOS, where it
         * took 106 under a check folder of the user temporary folder. The check binds it, and connects to none of them
         * ([Profiles.check]). Every other profile denies the `loop` prefix there, so no agent, hook or other check reads a
         * check's folder.
         */
        val TEMP_ROOT: Path get() = Profiles.real(Path.of("/tmp"))

        /**
         * The object folder a `clone --shared` [workspace] borrows through its `objects/info/alternates`: the project's
         * [projectObjects], when a line, made absolute against the workspace's object folder, has its real path. The agent
         * and every check can write that file, so any other line is left out, never made readable; none without
         * [projectObjects] or for another workspace. The agent and the reviewer read it too.
         */
        fun sharedObjects(
            workspace: Path,
            projectObjects: Path?,
        ): List<Path> {
            val project = projectObjects?.let { Profiles.real(it) } ?: return emptyList()
            val objects = workspace.resolve(".git").resolve("objects")
            val alternates = objects.resolve("info").resolve("alternates")
            if (!Files.isRegularFile(alternates)) return emptyList()
            return runCatching { Files.readAllLines(alternates) }
                .getOrDefault(emptyList())
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") }
                .map { Profiles.real(objects.resolve(it)) }
                .filter { it == project && it.isDirectory() }
                .distinct()
        }
    }
}

/**
 * What the checks holding a resource need in their profile (m5-26): for a kind, what its provider ([providerOf])
 * declares for each entry of [declarations], the workflow's `resources:`, of that kind
 * ([ResourceProvider.sandboxNeeds]), together. The lock picks the entry after the check asked for the kind, so its
 * profile gets the needs of every entry of the kind. A kind no provider serves, a plain lock, needs nothing.
 */
class CheckResources(
    private val declarations: List<ResourceDeclaration>,
    private val providerOf: (kind: String) -> ResourceProvider?,
) {
    /**
     * What a check in [workspace] holding a resource of [kind] needs, the owner's home being [home]. Throws what the
     * provider throws.
     */
    fun needs(
        kind: String,
        home: Path,
        workspace: Path,
    ): ResourceSandboxNeeds {
        val provider = providerOf(kind) ?: return ResourceSandboxNeeds.NONE
        val each = declarations.filter { it.kind == kind }.map { provider.sandboxNeeds(it, home, workspace) }
        return ResourceSandboxNeeds(
            machServices = each.flatMap { it.machServices }.distinct(),
            writable = each.flatMap { it.writable }.distinct(),
            unixSockets = each.flatMap { it.unixSockets }.distinct(),
            pseudoTerminal = each.any { it.pseudoTerminal },
            otherProcesses = each.any { it.otherProcesses },
        )
    }

    companion object {
        /** No resource needs anything: a workflow with no `resources:`, or a caller that holds none. */
        val NONE: CheckResources = CheckResources(emptyList()) { null }
    }
}

/** What the sandbox denied one check process, in order, and the [gap] it knows of, null when it knows of none. */
data class CheckDenials(
    val denials: List<SandboxDenial>,
    val gap: DenialsGap?,
)

/**
 * The denials of a process are not all known: [dropped] past the cap were left out, or null when how many are missing is
 * unknown, and [reason] says why. The core records it as a `sandbox_denials_incomplete` event.
 */
data class DenialsGap(
    val dropped: Int?,
    val reason: String,
)
